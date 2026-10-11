package com.virtheart.palink.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.mongodb.ConnectionString;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOptions;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.agent.TaskQueue;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.file.ObjectKeys;
import com.virtheart.palink.core.file.ObjectStore;
import com.virtheart.palink.core.file.Rendition;
import com.virtheart.palink.core.file.StorageProperties;
import com.virtheart.palink.core.model.MessageWriter;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.vo.ConversationVO;
import com.virtheart.palink.entity.vo.MessageVO;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.service.ConversationService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Filters.in;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Sorts.orderBy;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Sorts.descending;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.inc;
import static com.mongodb.client.model.Updates.max;
import static com.mongodb.client.model.Updates.setOnInsert;
import static com.mongodb.client.model.Updates.set;

/**
 * 一对一会话与消息，存在 MongoDB 里，直接用官方驱动而不是 Spring Data：
 * 本工程引的是 {@code spring-boot-starter-mongodb}，类路径上只有 mongodb-driver-sync，
 * 没有 spring-data-mongodb；而契约里那几个动作（$inc 取号、唯一索引、按游标增量查）本来就是驱动 API 的形状，
 * 为此再引一层映射框架只会多一套要学的失效语义。
 *
 * <p>库名取自连接串（{@code spring.mongodb.uri} 里那个 {@code /cue}），不在配置里落第二份。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationServiceImpl implements ConversationService {

    private static final String CONVERSATIONS = MessageWriter.CONVERSATIONS;

    private static final String MESSAGES = MessageWriter.MESSAGES;

    private static final String READ_STATES = MessageWriter.READ_STATES;

    /** 取号与插入的唯一出口，用户消息与 Agent 回复共用。 */
    private final MessageWriter messageWriter;

    private final AgentMapper agentMapper;

    /** 用户消息落库后往里放一条任务，由 TaskPoller 领取执行；这个请求不等模型。 */
    private final TaskQueue taskQueue;

    /** 新消息进队列之前，这条会话里没人表过态的授权要先作废（不变式写在 {@code ConfirmService#expireStale}）。 */
    private final ConfirmService confirmService;

    /** 会话列表里的头像是给端上直接画的，库里那一列存的是 key，出口在这一处展开。 */
    private final AvatarView avatarView;

    /** 消息里的图片与文件：content 只存 key，可用链接在出口现签。 */
    private final ObjectStore objectStore;

    private final StorageProperties storageProperties;

    @PostConstruct
    void ensureIndexes() {
        MongoDatabase db = messageWriter.database();
        // 这三条唯一索引是契约里的幂等基石，建不出来就等于重复消息会静默落库，所以让它直接失败而不是吞掉。
        db.getCollection(CONVERSATIONS).createIndex(new Document("userId", 1).append("agentId", 1),
            new IndexOptions().unique(true).name("uk_user_agent"));
        db.getCollection(CONVERSATIONS).createIndex(new Document("userId", 1).append("lastMessageAt", -1),
            new IndexOptions().name("idx_user_recent"));
        db.getCollection(MESSAGES).createIndex(new Document("conversationId", 1).append("seq", 1),
            new IndexOptions().unique(true).name("uk_conversation_seq"));
        db.getCollection(READ_STATES).createIndex(new Document("userId", 1).append("conversationId", 1),
            new IndexOptions().unique(true).name("uk_user_conversation"));
        log.info("IM 集合就绪，库={} 集合={}/{}/{}", db.getName(), CONVERSATIONS, MESSAGES, READ_STATES);
    }

    @Override
    public Page<ConversationVO> page(Long userId, long current, long size) {
        MongoCollection<Document> conversations = database().getCollection(CONVERSATIONS);
        Bson filter = eq("userId", userId);
        long total = conversations.countDocuments(filter);
        List<Document> rows = conversations.find(filter)
            .sort(orderBy(descending("lastMessageAt"), descending("_id")))
            .skip((int) ((current - 1) * size))
            .limit((int) size)
            .into(new ArrayList<>());
        Page<ConversationVO> page = new Page<>(current, size, total);
        page.setRecords(toVOList(userId, rows));
        return page;
    }

    @Override
    public ConversationVO open(Long userId, Long agentId) {
        Agent agent = requireAgent(userId, agentId);
        MongoCollection<Document> conversations = database().getCollection(CONVERSATIONS);
        Document existing = conversations.find(and(eq("userId", userId), eq("agentId", agentId))).first();
        if (existing != null) {
            return toVO(userId, existing, agent);
        }
        Date now = new Date();
        Document doc = new Document("_id", new ObjectId())
            .append("userId", userId)
            .append("agentId", agentId)
            .append("nextSeq", 1L)
            .append("lastMessageAt", now)
            .append("lastType", null)
            .append("lastDigest", "")
            .append("status", "ACTIVE")
            .append("createTime", now)
            .append("updateTime", now);
        try {
            conversations.insertOne(doc);
        }
        catch (MongoWriteException ex) {
            if (!isDuplicate(ex)) {
                throw ex;
            }
            // 两个人同时点进同一个 Agent 的会话是正常事：谁输掉竞争就回来读赢的那条，不报错
            Document raced = conversations.find(and(eq("userId", userId), eq("agentId", agentId))).first();
            return toVO(userId, raced, agent);
        }
        return toVO(userId, doc, agent);
    }

    @Override
    public ConversationVO get(Long userId, String conversationId) {
        Document conversation = requireConversation(userId, conversationId);
        return toVO(userId, conversation, requireAgent(userId, conversation.getLong("agentId")));
    }

    @Override
    public List<MessageVO> messages(Long userId, String conversationId, long sinceSeq, Long beforeSeq, int limit) {
        requireConversation(userId, conversationId);
        ObjectId cid = new ObjectId(conversationId);
        MongoCollection<Document> collection = database().getCollection(MESSAGES);
        List<Document> rows;
        if (sinceSeq > 0) {
            rows = collection.find(and(eq("conversationId", cid), gt("seq", sinceSeq)))
                .sort(ascending("seq"))
                .limit(limit)
                .into(new ArrayList<>());
        }
        else {
            Bson filter = beforeSeq == null
                ? eq("conversationId", cid)
                : and(eq("conversationId", cid), lt("seq", beforeSeq));
            // 取最近一页与向前翻都要"最新的先拿"，所以按 seq 倒序取，再翻回升序交给客户端
            rows = collection.find(filter).sort(descending("seq")).limit(limit).into(new ArrayList<>());
            Collections.reverse(rows);
        }
        return rows.stream().map(this::toMessageVO).toList();
    }

    @Override
    public MessageVO appendUserMessage(Long userId, String conversationId, String type, String content) {
        Document conversation = requireConversation(userId, conversationId);
        String messageType = StrUtil.isBlank(type) ? "TEXT" : type;
        // 非文本类型的载荷必须是 JSON 对象：现在就拦住，比让客户端在渲染分支里遇到半截数据好查
        if (!"TEXT".equals(messageType) && !JSONUtil.isTypeJSONObject(content)) {
            throw new BizException(HttpStatus.BAD_REQUEST.value(), messageType + " 类型的 content 要是 JSON 对象");
        }
        // 图片与文件只认 key，而且必须落在本人命名空间：桶私有，把能打开的链接写进消息体
        // 就等于在 Mongo 里冻了一条会过期的地址——历史消息会整片打不开，且无法重签（key 没存）。
        if ("IMAGE".equals(messageType) || "FILE".equals(messageType)) {
            ObjectKeys.requireOwned(JSONUtil.parseObj(content).getStr("key"), userId);
        }
        Document doc = messageWriter.append(conversationId, "USER", userId, messageType, content, "FINAL");
        long seq = doc.getLong("seq");
        // 先作废这条会话里没人表过态的授权，再入队（不变式与理由写在 ConfirmService#expireStale）。
        // 顺序反了就是"用户发了条新消息，结果这一条和上一条都跑不了"：普通回合会清状态槽，
        // 那条未决的 ASKING 于是静默失效，而账上的 PENDING 永远不会有人应答。
        // 这一步放在同一个 try 里：它每行要碰 Mongo 两次（读卡片 + findOneAndUpdate），Mongo 抖动是
        // 活失败面，掉在 catch 之外就成了"客户端吃了 500、服务端一句可查的都没有"。失败仍然照旧传出
        // （不吞、不重试），catch 只负责说清是哪一段——两段都可能抛，那句话必须分得开。
        try {
            confirmService.expireStale(conversationId, userId);
            // 不再直接 submit 线程池：入队由 cue_task 管串行与重启不丢（spec §4）
            taskQueue.enqueue(conversation.getLong("agentId"), userId, conversationId, seq);
        }
        catch (RuntimeException ex) {
            // Mongo 已经落了这条 USER 消息，MySQL 却没接住对应的任务：这条消息永远不会有回复。
            // 异常照旧往上抛（客户端拿到 500，不能假装成功），但必须把定位那一行的两个键打进日志——
            // 没有它，事后连"丢的是哪一条"都查不出来（两个存储之间没有事务，这是既有形状，见 Task 13/16 的补偿讨论）。
            // 可能是这两段中的<b>任何一段</b>抛的（先作废未决授权、再入队），栈顶说清是哪一个；
            // 只写"入队失败"会把作废那一步的 Mongo 失败误报成 MySQL 那一步。
            log.error("新消息已写进 Mongo，但随后的两步之一失败（先作废这条会话的未决授权、再入队回复任务），"
                + "这条消息没有回复 conversationId={} seq={}", conversationId, seq, ex);
            throw ex;
        }
        return toMessageVO(doc);
    }

    @Override
    public void markRead(Long userId, String conversationId, long seq) {
        requireConversation(userId, conversationId);
        database().getCollection(READ_STATES).updateOne(
            and(eq("userId", userId), eq("conversationId", new ObjectId(conversationId))),
            combine(max("lastReadSeq", seq), setOnInsert("createTime", new Date())),
            new UpdateOptions().upsert(true));
    }

    /**
     * 按 ID 取会话并确认归属。
     *
     * <p>不存在与不是他的一律同一个 404：分开返回等于让外人用状态码猜哪些会话真的存在。
     */
    private Document requireConversation(Long userId, String conversationId) {
        ObjectId id;
        try {
            id = new ObjectId(conversationId);
        }
        catch (IllegalArgumentException ex) {
            throw new BizException(HttpStatus.BAD_REQUEST.value(), "会话 ID 格式不对");
        }
        Document doc = database().getCollection(CONVERSATIONS).find(and(eq("_id", id), eq("userId", userId))).first();
        if (doc == null) {
            throw BizException.notFound("会话不存在");
        }
        return doc;
    }

    private Agent requireAgent(Long userId, Long agentId) {
        Agent agent = agentMapper.selectOne(Wrappers.<Agent>lambdaQuery()
            .eq(Agent::getId, agentId)
            .eq(Agent::getUserId, userId));
        if (agent == null) {
            throw BizException.notFound("智能体不存在");
        }
        return agent;
    }

    private List<ConversationVO> toVOList(Long userId, List<Document> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> agentIds = rows.stream().map(doc -> doc.getLong("agentId")).distinct().toList();
        Map<Long, Agent> agents = new HashMap<>();
        agentMapper.selectList(Wrappers.<Agent>lambdaQuery()
                .in(Agent::getId, agentIds)
                .eq(Agent::getUserId, userId))
            .forEach(agent -> agents.put(agent.getId(), agent));
        Map<ObjectId, Long> readCursors = readCursors(userId, rows.stream().map(doc -> doc.getObjectId("_id")).toList());
        List<ConversationVO> result = new ArrayList<>(rows.size());
        for (Document row : rows) {
            result.add(toVO(row, agents.get(row.getLong("agentId")), readCursors.get(row.getObjectId("_id"))));
        }
        return result;
    }

    /**
     * 一次取回这批会话的已读游标：未读数要在列表页算出来，
     * 但库里不落"未读数"这一列——它是两个游标的差，存起来就是一份必然漂移的冗余。
     */
    private Map<ObjectId, Long> readCursors(Long userId, List<ObjectId> conversationIds) {
        Map<ObjectId, Long> cursors = new HashMap<>();
        database().getCollection(READ_STATES)
            .find(and(eq("userId", userId), in("conversationId", conversationIds)))
            .forEach(state -> cursors.put(state.getObjectId("conversationId"), state.getLong("lastReadSeq")));
        return cursors;
    }

    private ConversationVO toVO(Long userId, Document doc, Agent agent) {
        Document state = database().getCollection(READ_STATES)
            .find(and(eq("userId", userId), eq("conversationId", doc.getObjectId("_id"))))
            .first();
        return toVO(doc, agent, state == null ? 0L : state.getLong("lastReadSeq"));
    }

    private ConversationVO toVO(Document doc, Agent agent, Long lastReadSeq) {
        long nextSeq = doc.getLong("nextSeq");
        long lastSeq = nextSeq - 1;
        long read = lastReadSeq == null ? 0L : lastReadSeq;
        ConversationVO vo = new ConversationVO();
        vo.setId(doc.getObjectId("_id").toHexString());
        vo.setAgentId(doc.getLong("agentId"));
        vo.setLastSeq(lastSeq);
        vo.setUnread(Math.max(0L, lastSeq - read));
        vo.setLastDigest(StrUtil.nullToEmpty(doc.getString("lastDigest")));
        vo.setLastType(doc.getString("lastType"));
        vo.setLastMessageAt(timeOf(doc, "lastMessageAt"));
        if (agent != null) {
            vo.setAgentName(agent.getName());
            vo.setAgentAvatar(avatarView.url(agent.getAvatar()));
            vo.setAgentAvatarKey(avatarView.key(agent.getAvatar()));
        }
        return vo;
    }

    private MessageVO toMessageVO(Document doc) {
        MessageVO vo = new MessageVO();
        vo.setId(doc.getObjectId("_id").toHexString());
        vo.setConversationId(doc.getObjectId("conversationId").toHexString());
        vo.setSeq(doc.getLong("seq"));
        vo.setSenderType(doc.getString("senderType"));
        vo.setSenderId(doc.getLong("senderId"));
        vo.setType(doc.getString("type"));
        vo.setContent(withAccessUrl(vo.getType(), doc.getString("content")));
        vo.setStatus(doc.getString("status"));
        vo.setCreateTime(timeOf(doc, "createTime"));
        vo.setUpdateTime(timeOf(doc, "updateTime"));
        return vo;
    }

    /**
     * 图片与文件在出口补一条现签的 {@code url}：库里那条 content 只有 key。
     *
     * <p>这条链接只在这次响应里活着，端上要用它当缓存键的话得用 key 而不是它——每次签出来的字符串都不同。
     * 其余类型与缺 key 的半截数据原样交回，不替客户端猜内容。
     *
     * @param type    消息类型
     * @param content 落库的 content 原值
     * @return 带可用链接的 content 字符串
     */
    private String withAccessUrl(String type, String content) {
        boolean image = "IMAGE".equals(type);
        if (!image && !"FILE".equals(type)) {
            return content;
        }
        if (!JSONUtil.isTypeJSONObject(content)) {
            return content;
        }
        JSONObject obj = JSONUtil.parseObj(content);
        String key = obj.getStr("key");
        if (key == null || key.isBlank()) {
            return content;
        }
        // 图片出 preview 档，文档原样给：pdf/docx 上挂图片处理算子会被七牛判成处理失败
        Rendition rendition = image ? Rendition.PREVIEW : Rendition.ORIGINAL;
        obj.set("url", objectStore.accessUrl(key, storageProperties.getContentTtl(), rendition));
        return obj.toString();
    }

    /**
     * 取时间字段。
     *
     * <p>不能写 {@code doc.get(field, LocalDateTime.class)}：裸驱动的 Document 把 BSON date 解成
     * java.util.Date（Spring Data 才做那层转换），照那样写会在读回已有数据时抛 ClassCastException。
     * 两种类型都兼容，是为了让不同时写进来的数据都能读出来，不是留着两套口径。
     */
    private static LocalDateTime timeOf(Document doc, String field) {
        Object value = doc.get(field);
        if (value == null) {
            return null;
        }
        if (value instanceof LocalDateTime dateTime) {
            return dateTime;
        }
        if (value instanceof Date date) {
            return LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
        }
        throw new IllegalStateException("字段 " + field + " 存的是 " + value.getClass().getName() + "，不是时间");
    }

    private static boolean isDuplicate(MongoWriteException ex) {
        return ErrorCategory.fromErrorCode(ex.getError().getCode()) == ErrorCategory.DUPLICATE_KEY;
    }

    private MongoDatabase database() {
        return messageWriter.database();
    }
}
