package com.virtheart.palink.core.agent;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.model.MessageWriter;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import io.agentscope.core.message.ToolUseBlock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.mongodb.client.model.Filters.eq;

/**
 * 授权请求的账本与卡片。
 *
 * <p>卡片内容只从 {@link ToolUseBlock#getInput()} 生成（spec §4.2）：用户点头的那份参数与
 * 恢复时真正执行的那份，必须是同一份数据的两个视图。
 *
 * <p>这条同源性也解释了为什么卡片里没有任何"当前设定"的整段复述：系统提示词那份
 * {@code <自我设定>} 是本轮开始前拼的（{@code AgentReplyService} 每任务只拼一次），而一次任务里
 * 连着提两次改动时工具视图已经前进。旧值因此只从这一行的档案取，且只取被提议的那几项。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfirmService {

    /**
     * 提议键 → 卡片上的中文标签。只认识 persona 那四个键，别的工具将来自己扩。
     *
     * <p>这里的迭代顺序<b>就是</b>卡片上的行序（性别、年纪、喜好、人格描述），所以用 LinkedHashMap 而不是
     * {@code Map.of}：被挂起那次的 input 在框架里会被防御拷贝成 HashMap，遍历顺序由键的哈希决定，
     * 跟着它走等于让同一份提议在端上换一副行序。
     */
    private static final Map<String, String> LABELS = labelTable();

    private final PendingConfirmMapper pendingMapper;

    private final MessageWriter messageWriter;

    /** 表态生效后要入的就是恢复任务（Task 9 把它领走跑第二次 call）。 */
    private final TaskQueue taskQueue;

    /**
     * 卡片消息的 content。
     *
     * @param agent  当前档案（旧值从这来）
     * @param block  被挂起的那次调用
     * @param status 见 {@link ConfirmStates}
     * @return JSON：{@code {toolCallId,toolName,title,status,fields:[{key,label,oldValue,newValue}]}}
     */
    public static String cardContent(Agent agent, ToolUseBlock block, String status) {
        Map<String, Object> input = block.getInput();
        JSONArray fields = new JSONArray();
        for (Map.Entry<String, String> label : LABELS.entrySet()) {
            // 认不出的键进不了循环（循环由 LABELS 驱动），值为 null 的也不算提议：
            // PersonaTools 把 null 当作"这一项不改"，列出来就是让用户去点头一件什么都不会发生的事
            Object proposed = input.get(label.getKey());
            if (proposed == null) {
                continue;
            }
            fields.add(new JSONObject()
                .set("key", label.getKey())
                .set("label", label.getValue())
                .set("oldValue", oldValueOf(agent, label.getKey()))
                .set("newValue", displayValue(label.getKey(), proposed)));
        }
        return new JSONObject()
            .set("toolCallId", block.getId())
            .set("toolName", block.getName())
            // 标题按**工具名**判，不按"这次有没有被提议的 persona 键"判：退化情形是四个提议值全为 null
            // （PersonaTools 把 null 当"不改这一列"），那时 fields 为空而 toolName 明明写着
            // agent_update_persona——跟着 fields 走，卡片就会说"想执行一个操作"，那是卡片在说谎。
            // 也不能跟着第一个键走：真实的提议总是带着 expect_* 那几个复核值，而框架把 input 防御拷贝成
            // HashMap，expect_persona 在哈希序里正好排在 persona 前面。
            .set("title", AgentPermissions.PERSONA_TOOL.equals(block.getName())
                ? "「" + agent.getName() + "」想更新自己的设定" : "「" + agent.getName() + "」想执行一个操作")
            .set("status", status)
            .set("fields", fields)
            .toString();
    }

    /**
     * 把一次挂起落成账本 + 会话里的一张卡片。
     *
     * <p>顺序是"先插账本、再发消息、最后回填 messageId"：反过来一旦账本插入失败，会话里就留下
     * 一张点了没反应的卡片——那比少一张卡更糟。
     *
     * <p>另外两个方向也要知道，它们都留下一条 {@code message_id} 仍是空串的 PENDING 行：
     * {@code append} 抛（Mongo 挂了）时压根没有卡片指着它；{@code append} 成功而回填用的
     * {@code updateById} 抛时，会话里<b>确实有一张卡</b>，但账本说不出它指向哪一条，端上点它
     * 会被 {@link #decide} 按"确认请求不存在"退回。这里不加 try/catch、不做补偿、不回滚：
     * 两种行的状态都是 PENDING，最终由 Task 10 的回收器按 {@code expires_at} 作废——作废路径
     * 本来就是为它们存在的，多删一次反而要把它们抹掉。
     *
     * @param task  当前任务（提供 conversationId / agentId / userId）
     * @param agent 当前档案，且必须是<b>已反映本轮已生效的 persona 写入</b>的那一行：恢复回合
     *              （Task 9）里第一次提议被批准后工具会写 {@code cue_agent}，第二次提议的旧值要取写后的
     *              新值——沿用进任务时读到的那一份，卡片就是在让用户点头一件已经改掉的事
     *              （Task 9 的验收条件之一，本任务只留话不实现）
     * @param block 被挂起的调用
     * @return 落库后的行（messageId 已回填成卡片消息的 id）
     */
    public PendingConfirm openCard(AgentTask task, Agent agent, ToolUseBlock block) {
        PendingConfirm row = new PendingConfirm();
        row.setConversationId(task.getConversationId());
        row.setAgentId(task.getAgentId());
        row.setUserId(task.getUserId());
        row.setToolCallId(block.getId());
        row.setToolName(block.getName());
        row.setProposed(JSONUtil.toJsonStr(new JSONObject()
            .set("id", block.getId()).set("name", block.getName()).set("input", block.getInput())));
        row.setStatus(ConfirmStates.PENDING);
        row.setExpiresAt(LocalDateTime.now().plusMinutes(ConfirmPolicy.TTL_MINUTES));
        // 空串而不是 null 是 DDL 层定的：V3 的 message_id 是 NOT NULL 且没有默认值，而 MyBatis-Plus
        // 把值为 null 的字段整个从 INSERT 里省掉（application.yaml 的 db-config 没有 insert-strategy
        // 覆盖），留 null 就是真库上的 ERROR 1364——每一次 ASKING 都任务失败，用户永远等不到卡片。
        // "卡片消息还没落成"在本仓就叫空串（Agent.avatar、likes 都是空串=没有）。列保持 NOT NULL
        // 无默认是对的：账本行必须说得出它指向哪张卡片，所以要动的这一侧是 Java，不是已经应用过的 V3。
        row.setMessageId("");
        pendingMapper.insert(row);

        Document doc = messageWriter.append(task.getConversationId(), "AGENT",
            task.getAgentId(), "AUTHORIZATION", cardContent(agent, block, ConfirmStates.PENDING), "FINAL");
        row.setMessageId(doc.getObjectId("_id").toHexString());
        pendingMapper.updateById(row);
        return row;
    }

    /**
     * 用户表态。
     *
     * <p>时序是<b>"读卡片 → 认领 → 入队 → 改卡"</b>，每一处先后都在防一件具体的事：
     * <ul>
     *   <li><b>先读卡片</b>：排队键要取自那张卡片消息（{@code TaskQueue#enqueueConfirm} 的解释），
     *       而认领之后就没有"不改任何东西就能退回"的机会了。读不回来就整条拒绝、一个字都不改。</li>
     *   <li><b>认领带 {@code status='PENDING'} 前置条件</b>：返回 0 说明这条已经被处理过（连点两次、
     *       或回收器抢先），此时一个字都不许再动——重复入队等于让同一个提议再跑一次模型。</li>
     *   <li><b>入队排在改卡之前</b>：入队花的是真钱（模型再跑一轮），改卡只是显示。反过来把改卡放在
     *       前面，一次 Mongo 抖动就会让"用户已经点了同意"静默丢掉——账本已是终态而恢复永不发生，
     *       那种半状态没人会去查。现在这个顺序里改卡失败留下的是<b>一张停在"待确认"的卡片</b>：
     *       用户再点一次，认领返回 0，日志里多一行，不会重复执行。两个方向都有兜法，
     *       只有这个顺序不会把表态吞掉。</li>
     * </ul>
     *
     * <p>改卡那一步<b>不加 try/catch</b>：异常从这里传出去就是这次请求失败，端上会看见；
     * 在这里吞掉才是把同一件事藏第二次。
     *
     * @param userId     点的人，必须等于这条记录的归属人
     * @param toolCallId 框架的 {@code ToolUseBlock.id}
     * @param confirmed  true 同意，false 拒绝
     * @throws BizException 这条记录不存在、不属于这个人，或它指的那张卡片读不回来（三种都按"不存在"说，
     *                      哪一种都不外泄别人的账上有没有这个 id）
     */
    public void decide(Long userId, String toolCallId, boolean confirmed) {
        PendingConfirm row = pendingMapper.selectOne(Wrappers.<PendingConfirm>lambdaQuery()
            .eq(PendingConfirm::getToolCallId, toolCallId)
            .eq(PendingConfirm::getUserId, userId));
        Document card = row == null ? null : readCard(row);
        if (card == null) {
            // 两种"没有这张卡"合并处理：
            //   1) 没这条，或者它属于别人——不区分"没这条"和"不是你的"，后者等于告诉调用方这个 id
            //      存在于别人的账上；
            //   2) 账本有行而卡片读不回来，即 openCard 那两种残留（message_id 停在空串 / 消息已不在会话里）。
            // 第 2 种不许为它现编一个排序键：端上没有卡可点，而它也没有消息 seq 可用于排队，
            // 留着的意义就是让 Task 10 的回收器按 expires_at 作废它。
            throw BizException.notFound("确认请求不存在");
        }
        String to = confirmed ? ConfirmStates.ALLOWED : ConfirmStates.DENIED;
        if (pendingMapper.toTerminal(row.getId(), to, LocalDateTime.now()) == 0) {
            log.info("确认请求 {} 已是终态，忽略这次表态", toolCallId);
            return;
        }
        taskQueue.enqueueConfirm(row, card.getLong("seq"));
        messageWriter.updateAndPublish(row.getConversationId(), row.getMessageId(), withStatus(card, to));
    }

    /**
     * 把卡片那条消息原样读回来：既要确认它真的在，也要它带的 {@code seq} 与 {@code content}。
     *
     * <p>{@link ObjectId#isValid(String)} 一步都不能省：空串是 {@code openCard} 没落成卡片时留下的形状
     * （{@code append} 抛，或回填用的 {@code updateById} 抛，两种都停在空串），而 {@code new ObjectId("")}
     * 当场抛的是 {@code IllegalArgumentException}，那句文案说不清是什么不见了——调用方需要的是
     * "这条确认请求没有卡"，不是一个十六进制解析错误。
     * （Task 7 给 {@code MessageWriter#updateAndPublish} 补的是同一条纪律。）
     *
     * @param row 账本行
     * @return 消息文档；{@code message_id} 是空串/非法 id，或那条消息已经不在会话里时返回 null
     */
    private Document readCard(PendingConfirm row) {
        String messageId = row.getMessageId();
        if (!ObjectId.isValid(messageId)) {
            return null;
        }
        return messageWriter.messages().find(eq("_id", new ObjectId(messageId))).first();
    }

    /**
     * 卡片换状态：拿 {@link #readCard} 读回来的那份 content，只改 status，fields 原样留着。
     *
     * <p>不重新生成 fields：旧值那份快照就是用户点头时看到的东西，事后按新档案重算会变成另一张卡，
     * 而"我确认的是不是这张"这件事就再也没法回答了。
     *
     * <p>content 用 {@code nullToEmpty} 而不是直接递进去：{@code JSONUtil.parseObj(null)} 不报错而是
     * 返回一个<b>空对象</b>，那等于把整张卡抹成只剩 {@code {"status":"..."}}；换成空串，parseObj 当场抛
     * JSONException，失败看得见。真实卡片的 content 由 {@link #openCard} 写成，不会是 null——
     * 这里防的是"已经是 null 了还默默写回去"那种更坏的结果，不是给这条路径加兜底。
     *
     * @param card   {@link #readCard} 读回来的那张卡片消息
     * @param status 目标状态，见 {@link ConfirmStates}
     * @return 改过的 content（整份替换给 {@code MessageWriter#updateAndPublish}）
     */
    private static String withStatus(Document card, String status) {
        String content = StrUtil.nullToEmpty(card.getString("content"));
        return JSONUtil.parseObj(content).set("status", status).toString();
    }

    /**
     * @return 按卡片行序排好的标签表（不可变；行序的解释见 {@link #LABELS} 字段注释）
     */
    private static Map<String, String> labelTable() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("gender", "性别");
        labels.put("age", "年纪");
        labels.put("likes", "喜好");
        labels.put("persona", "人格描述");
        return Collections.unmodifiableMap(labels);
    }

    /**
     * @param key   persona 四键之一
     * @param agent 当前档案
     * @return 卡片上那一行的旧值；库里存的是枚举值或数字，这里出的是给人看的那份
     */
    private static String oldValueOf(Agent agent, String key) {
        return switch (key) {
            case "gender" -> displayGender(agent.getGender());
            case "age" -> agent.getAge() == null ? "" : String.valueOf(agent.getAge());
            case "likes" -> agent.getLikes() == null ? "" : agent.getLikes();
            case "persona" -> agent.getPersona() == null ? "" : agent.getPersona();
            default -> "";
        };
    }

    /**
     * @param key   提议的键
     * @param value 提议的新值（{@link #cardContent} 已保证非 null）
     * @return 卡片上那一行的新值
     */
    private static String displayValue(String key, Object value) {
        if ("gender".equals(key)) {
            return displayGender(String.valueOf(value));
        }
        return String.valueOf(value);
    }

    /** 卡片给人看，所以是"女"而不是 FEMALE；库里存的仍是枚举值。 */
    private static String displayGender(String gender) {
        if ("MALE".equalsIgnoreCase(gender)) {
            return "男";
        }
        if ("FEMALE".equalsIgnoreCase(gender)) {
            return "女";
        }
        return "未设定";
    }
}
