package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.virtheart.palink.core.realtime.RealtimeEvent;
import com.virtheart.palink.core.realtime.RealtimePublisher;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Date;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.inc;
import static com.mongodb.client.model.Updates.set;

/**
 * 往会话里写一条消息：取号、插入、更新列表摘要、发出叫醒事件，全都只在这里做一份。
 *
 * <p>用户发的和 Agent 回的走同一条路——"谁发的"只是参数。之前只有用户能写，
 * 等接 Agent 回复时再复制一遍取号逻辑，就会出现两套顺序口径。
 *
 * <p>发布点只在这个类里（spec §3.3）：新消息由 {@code append} 发 {@code message.created}，
 * 改一条已存在的消息由 {@code updateAndPublish} 发 {@code message.updated}——事件跟着写库一起发生，
 * 不需要在各个调用方各接一遍。
 *
 * <p>库名从 {@code spring.mongodb.uri} 的路径段推导（.../cue），不在配置里落第二份。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MessageWriter {

    public static final String CONVERSATIONS = "cue_conversation";

    public static final String MESSAGES = "cue_message";

    public static final String READ_STATES = "cue_read_state";

    /** 摘要列只存这么长：列表页一次拉几十行，全文进摘要会把行宽撑爆。 */
    private static final int DIGEST_MAX = 60;

    private final MongoClient mongoClient;

    /** 发布口只有这一处注入点（spec §3.3）：{@code append} 与 {@code updateAndPublish} 各自写完即推，调用方接不到。 */
    private final RealtimePublisher realtimePublisher;

    @Value("${spring.mongodb.uri}")
    private String mongoUri;

    private String databaseName;

    @PostConstruct
    void resolveDatabaseName() {
        databaseName = new ConnectionString(mongoUri).getDatabase();
        if (StrUtil.isBlank(databaseName)) {
            throw new IllegalStateException("spring.mongodb.uri 里没有库名，消息无处可存");
        }
    }

    public MongoDatabase database() {
        return mongoClient.getDatabase(databaseName);
    }

    public MongoCollection<Document> conversations() {
        return database().getCollection(CONVERSATIONS);
    }

    public MongoCollection<Document> messages() {
        return database().getCollection(MESSAGES);
    }

    /**
     * 追加一条消息并返回落库后的文档。
     *
     * <p>取号与摘要更新合成一次原子 $inc：少了这条，列表页就得为了显示"最近一条"回头扫消息表。
     *
     * @param senderType USER / AGENT / SYSTEM
     * @param senderId   按 senderType 分别指向 cue_user.id 或 cue_agent.id；SYSTEM 传 null
     * @param type       TEXT / IMAGE / FILE / ORDER / AUTHORIZATION
     * @param status     FINAL 定稿；STREAMING 表示还在往里写
     * @return 落库后的文档，含分配到的 seq
     */
    public Document append(String conversationId, String senderType, Long senderId, String type, String content,
                           String status) {
        ObjectId cid = new ObjectId(conversationId);
        // 存瞬时而不是 LocalDateTime：驱动把 LocalDateTime 按 UTC 编码，本地几点就当成几点存，
        // 读回来再套一次时区，界面上会整整差掉一个时区差（+08 时 04:46 发出去显示成 12:46）。
        Date now = new Date();
        // digest 先算进局部变量：会话行的 lastDigest 与事件里的 digest 必须是同一份——
        // 分两处 inline 各调一次 digest(content)，就是在等两套截断规则悄悄漂移（"一份口径只活在一个地方"）。
        String digest = digest(type, content);
        Document conversation = conversations().findOneAndUpdate(eq("_id", cid),
            combine(inc("nextSeq", 1L),
                set("lastMessageAt", now),
                set("lastType", type),
                set("lastDigest", digest),
                set("updateTime", now)),
            new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (conversation == null) {
            throw new IllegalStateException("会话不存在：" + conversationId);
        }
        long seq = conversation.getLong("nextSeq") - 1;
        Document doc = new Document("_id", new ObjectId())
            .append("conversationId", cid)
            .append("seq", seq)
            .append("senderType", senderType)
            .append("senderId", senderId)
            .append("type", type)
            .append("content", content)
            .append("status", status)
            .append("createTime", now)
            .append("updateTime", now);
        messages().insertOne(doc);
        // 发布放在插入成功之后：事件的意思是"这有了一条新消息"，库里还没有就先叫醒客户端是骗人。
        // userId/agentId 顺手从会话 post-image 上取——findOneAndUpdate 返回的 AFTER 文档本就带着这两个字段。
        publishQuietly(conversation.getLong("userId"), RealtimeEvent.messageCreated(
            conversationId, seq, conversation.getLong("agentId"),
            senderType, type, digest, System.currentTimeMillis()));
        return doc;
    }

    /**
     * 改一条已存在的消息并推 {@code message.updated}。
     *
     * <p>与会话行**无关**：摘要对非 TEXT 恒为空串（见 {@link #digest}），卡片从"待确认"变成
     * "已同意"不改列表那一行一个字，所以这里一行都不碰 {@code cue_conversation}——
     * 顺手 $inc 一个 nextSeq，等于给会话插入一条并不存在的消息。
     *
     * <p>content 整份替换、事件也整份带：卡片的 content 每次都由
     * {@code ConfirmService.cardContent(agent, block, status)} 重新生成一份，"改了哪几个字段"
     * 这个问题在这里没有答案可给——端上按 {@code messageId} 整体换掉那一条就对了。
     *
     * <p>顺序是<b>先读会话（读不到就抛）→ 再改消息（改不到也抛）→ 最后推</b>。先改后读看起来省一次判断，
     * 实际留下的是"卡已改而端上永远不知道"这种最难查的半状态，所以照 {@link #append} 的同样纪律：
     * 会话不见了就当这次没发生，不做"改完再悄悄不发事件"的兜底。
     *
     * @param conversationId 会话 id：只为取 userId（事件要推给对的人）。{@code append} 的 userId 是从它
     *                       那次 {@code findOneAndUpdate} 的会话 post-image 上顺手拿的，而这里不写会话行、
     *                       没有 post-image 可拿，只能自己 {@code find} 一次——这是本任务唯一一次额外的会话读，
     *                       不是漏优化：别为此去改 {@code append}，也别给消息文档加 userId 字段（那是别的任务的树）
     * @param messageId      消息 id
     * @param content        新 content，整份替换
     * @return 改完后的那条消息（AFTER 版本：调用方按它取 seq 与 type）
     * @throws IllegalStateException 会话不存在（改之前就抛，消息一个字都没动），或消息不存在（同样什么都没改成）；
     *         id 空白或不是合法 ObjectId 也走这两条——账本里的 {@code message_id} 按设计可以是空串
     *         （卡片没落成的那类行由 T10 按 TTL 收），那种行就是"消息不存在"，不是参数格式错误
     */
    public Document updateAndPublish(String conversationId, String messageId, String content) {
        // 两个 id 都先过 ObjectId.isValid 再进 not-found 分支：new ObjectId("") 当场抛
        // IllegalArgumentException("state should be: hexString has 24 characters")，那句既不是下面两条
        // IllegalStateException，也说不清是什么不见了——而"各自说清少了什么"正是这两条分支的全部意义。
        Document conversation = ObjectId.isValid(conversationId)
            ? conversations().find(eq("_id", new ObjectId(conversationId))).first()
            : null;
        if (conversation == null) {
            throw new IllegalStateException("会话不存在：" + conversationId);
        }
        Date now = new Date();
        Document updated = ObjectId.isValid(messageId)
            ? messages().findOneAndUpdate(eq("_id", new ObjectId(messageId)),
                combine(set("content", content), set("updateTime", now)),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER))
            : null;
        if (updated == null) {
            throw new IllegalStateException("消息不存在，改不了：" + messageId);
        }
        // 与 append 同一条纪律：先落库后推；推失败由 publishQuietly 兜住，不影响这次修改
        publishQuietly(conversation.getLong("userId"), RealtimeEvent.messageUpdated(
            conversationId, messageId, updated.getLong("seq"), updated.getString("type"),
            content, now.getTime()));
        return updated;
    }

    /**
     * 发布失败只记日志：调用点在消息落库路径上，推送正确性不归这一层管。
     *
     * <p>接口契约（{@link RealtimePublisher#publish}）已写明"不许外抛"，这里仍然自己兜一层——
     * "写成功不受推送影响"是 append 对调用方的承诺，该落在这个类身上，而不是押在远端实现的自觉上
     * （将来换 Redis pub/sub 版时，这个承诺不会跟着实现一起被换掉）。
     *
     * <p>故意不加 {@code @Async}：本机线程发几条 JSON 是微秒级；异步反而引入线程池与事件顺序问题，不值得。
     */
    private void publishQuietly(long userId, RealtimeEvent event) {
        try {
            realtimePublisher.publish(userId, event);
        }
        catch (RuntimeException ex) {
            // 文案按真实覆盖面写：这个兜底从 Task 7 起同时兜 message.created 与 message.updated，
            // 再留一句"新消息事件推送失败"就是在描述另一条路径——排查时按这句话去找 append，会找错地方。
            log.warn("消息事件推送失败，不影响落库 user={} type={}", userId, event.type(), ex);
        }
    }

    /**
     * 摘要：文本换行压成空格再截断，否则列表行会被一条长消息撑高。
     *
     * <p>非文本一律空串：那类 content 是个 JSON 对象，截出来的半截 key 既没人显示也不该留在会话行里，
     * 端上是按 {@code lastType} 出本地化文案的（图片/文件/卡片各有各的说法）。
     */
    private static String digest(String type, String content) {
        if (!"TEXT".equals(type)) {
            return "";
        }
        return StrUtil.maxLength(StrUtil.nullToEmpty(content).replace("\n", " "), DIGEST_MAX);
    }
}
