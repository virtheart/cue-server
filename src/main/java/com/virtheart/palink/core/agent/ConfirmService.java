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
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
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
     * <p><b>同一次调用已经有行时复用那一行</b>（那一问按 {@code (tool_call_id, user_id)} 两个坐标去问，
     * 归属少了它就会借到<b>别人</b>账上同 id 的那一行——{@code tool_call_id} 是模型侧发的号，理由与后果
     * 写在 {@link PendingConfirmMapper#selectByToolCallId} 上；同一次调用在 {@code uk_tool_call} 上最多
     * 一行，V3:30）：一条回合同时挂两块、用户只点了其中一块时，框架会把没被应答的
     * 那块重新停在 ASKING 上再交回 {@code AgentReplyService#handleAsking}（见那里的注释），
     * 于是同一张卡会被再开一次。不兜住就是 {@code DuplicateKey} ⇒ 任务 FAILED ⇒ 用户这次点下去
     * 什么也没留下（再点也被 {@link #decide} 当终态忽略）。兜住之后这一轮收在"仍等用户表态"：
     * 不新增行、不新增卡、不抛。
     * <b>这是兜住，不是终态设计</b>——"答一张卡是否该把整批挂起调用一起答掉"（以及被批准那一块
     * 为什么在这一轮仍然没执行）归控制器的多卡语义决定，随那条决定一起写进 spec。
     *
     * <p><b>复用不看那一行的状态</b>，这是钉住的选择（{@code ConfirmCardTest#已有行是终态时同样复用…}），
     * 不是漏掉的分支：终态行（ALLOWED / DENIED / 回收器写的 EXPIRED）同样原样返回，所以
     * "回收器已把这条标成 EXPIRED 而上下文里还挂着这个块"这种矛盾态下的收场是确定的——
     * <b>卡片既不重开也不新开</b>，这一轮停在"仍等表态"而用户点不动（{@link #decide} 认它是终态）。
     * 要改这一条得先定上面那句批量语义：一行该不该代表整批、终态行该不该被重新打开，
     * 都在同一个决定里，归控制器与最终复核。
     *
     * @param task  当前任务（提供 conversationId / agentId / userId）
     * @param agent 当前档案，且必须是<b>已反映本轮已生效的 persona 写入</b>的那一行：恢复回合
     *              （Task 9）里第一次提议被批准后工具会写 {@code cue_agent}，第二次提议的旧值要取写后的
     *              新值——沿用进任务时读到的那一份，卡片就是在让用户点头一件已经改掉的事。
     *              这一点由调用方保证：{@code AgentReplyService.handleAsking} 在发卡片前按
     *              {@code (id, userId)} 重读一次档案，读不到才退回手上那一份
     * @param block 被挂起的调用
     * @return 账本行：这次新落成的那一条，或这次调用<b>已经有</b>的那一条（原样返回，不改它任何一列）
     */
    public PendingConfirm openCard(AgentTask task, Agent agent, ToolUseBlock block) {
        // 先问"这张卡是不是已经开过"，再决定插不插：递给它的两个参数是 block 的 id <b>和本轮任务的归属人</b>。
        // 第二个参数不是保险丝而是必需的一半：tool_call_id 由模型供应商发号，同一个 id 落在两个用户名下
        // 是可能的事，只按 id 问会让本轮借到别人那一行（不新开、不发卡，用户后来点自己的卡又是 404）。
        // 这一问最多回一行：uk_tool_call 是**单列全局**唯一键（V3:30，只有 tool_call_id 那一列），
        // 按它查就最多一行，再带上归属只会更窄。别把这条读法的两个坐标当成索引的形状。
        // （复用查找的键为什么写成具名方法而不是 wrapper，见 PendingConfirmMapper#selectByToolCallId 的注释）
        PendingConfirm existing = pendingMapper.selectByToolCallId(block.getId(), task.getUserId());
        if (existing != null) {
            // INFO 而不是 WARN：这是兜住路径的正常收场（仍等用户表态），不是运维要处理的事
            log.info("这次调用已经有账本行，卡片不重开：pending={} tool_call_id={} 状态={}",
                existing.getId(), existing.getToolCallId(), existing.getStatus());
            return existing;
        }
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
     * 把一次表态变成框架要的第二次调用输入。
     *
     * <p>{@code proposed} 里存的是<b>整个</b> ToolUseBlock（id + name + input）：框架按 id 配对，
     * 只存参数就配不上（spec §4.1）。
     *
     * <p><b>content 必须一并重建，这不是讲究而是框架要求</b>：执行工具前校验的是
     * {@code toolCall.getContent()} 那段 JSON 文本，不是 input（{@code ToolExecutor.java:204} →
     * {@code ToolValidator.validateInput(String, Map)}），而 {@code ToolUseBlock} 的构造<b>不会</b>
     * 从 input 反推 content（{@code ToolUseBlock.java:99-119}，{@code :113} 把 content 原样收下）。
     * 少了这一段时实测报 {@code Schema validation error: argument "content" is null}
     * （{@code ToolValidator.java:103-105} 把异常折成这句话返回，{@code ToolExecutor} 于是回一条
     * 错误的工具结果），结果是"用户点了同意、工具一次都没跑"。文本从<b>账本里的 input</b> 无损重建
     * （Task 6 的裁定：不许退回 {@code block.getContent()}——那次提议的 input 在框架里被防御拷贝成
     * HashMap，按键取第一个键取值都是掷硬币）。
     *
     * <p>这条 {@link UserMessage} <b>不带正文</b>，是核过框架的：空 content 被构造直接收下
     * （{@code Msg.java:149-153} 把 null 折成空表，{@code :166} 调用的
     * {@code validateRoleContent} 在 {@code :181-183} 遇到空 content 直接 return），而 HITL 那一条
     * 分支压根不把这封信追加进上下文（{@code ReActAgent.java:1751-1757} 只调
     * {@code validateAndAcceptConfirmResults} 与 {@code resumeAgent()}，{@code addToContext} 只出现在
     * :1747 与 :1766 那两条普通分支）。所以不需要占位文本：这条不是给人看的消息，是配对用的信封，
     * 塞一句假话反倒会被模型当人话读进去。
     *
     * <p>用的是 {@code ConfirmResult} 的<b>两参</b>构造（{@code ConfirmResult.java:48-50}，
     * {@code rules} 为 null）：本产品没有"以后都允许这一类操作"这个选项，用户点头的只<b>这一次</b>。
     * 框架只在 rules 非空时才往权限引擎里加规则（{@code ReActAgent.java:1976-1984}），于是恢复回合
     * 沿用挂起那轮落库的同一张表，<b>不会被 enrich</b>——恢复路径第一次真跑时核对的就是这件事
     * （派发补充 §4），断言在 {@code AgentReplyResumeTest}。
     *
     * @param row       那条未决授权（{@link PendingConfirm#getProposed()} 是当初 park 住的那次调用）
     * @param confirmed 用户是否同意；只有 {@link ConfirmStates#ALLOWED} 才是 true
     * @return 只带 confirm 元数据的用户消息，直接递给 {@code ReActAgent.call(msgs, ctx)}
     */
    public Msg resumeInput(PendingConfirm row, boolean confirmed) {
        JSONObject block = JSONUtil.parseObj(row.getProposed());
        // JSONObject 本身就是一个 Map<String,Object>，交出去由 ToolUseBlock 做防御拷贝。
        // 数字这一路对得上是核过的：hutool 把 26 读回 Integer，而框架把 input 里的值按参数的声明类型
        // 转换（ToolMethodInvoker.java:310 → JsonUtils.getJsonCodec().convertValue(value, paramType)），
        // PersonaTools 的 age/expect_age 都是 Integer，所以既不丢精度也不会类型不符。
        JSONObject input = block.getJSONObject("input");
        ToolUseBlock toolCall = new ToolUseBlock(block.getStr("id"), block.getStr("name"), input,
            JSONUtil.toJsonStr(input), null);
        return UserMessage.builder()
            .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, List.of(new ConfirmResult(confirmed, toolCall))))
            .build();
    }

    /**
     * 用户表态。
     *
     * <p><b>账本那两步（认领 + 入队恢复任务）在一个事务里</b>，改卡（Mongo）排在最后：
     * <ul>
     *   <li><b>全部成功</b>：账本 ALLOWED/DENIED、恢复任务已入队（排队键是卡片消息的 seq）、卡片已改写。</li>
     *   <li><b>什么都没发生</b>：任一步抛出去，账本回到 PENDING、恢复任务不存在、卡片仍停在"待确认"——
     *       三方一致，用户再点一次就是干净的一次。Mongo 不可用期间点卡会失败（可重试），这个代价是有意的：
     *       整个系统的消息都在 Mongo 上，它挂了本来就没有能成的写。</li>
     * </ul>
     * 剩下的唯一方向是"改卡成功而提交失败"（连接在 commit 那一刻断）：卡片显示已表态、账本仍是 PENDING、
     * 恢复任务不存在。它<b>不会</b>永久卡住，但兜它的不是"用户再点一次"——那种残留里 Mongo 写与
     * {@code message.updated} 都已经发出去了，端上那张卡已经变成"已同意"，不会再有第二次点。
     * 真正兜它的是 {@code ConfirmReaper}：到 {@code expires_at} 时把这条仍 PENDING 的账本与那张卡
     * 一起置 {@code EXPIRED}（逐行走 {@link #expireRow}，不是整会话那一条 {@link #expireStale}），最坏多挂 30 分钟。
     * 反过来说，派发补充 §2 那个"账本终态而恢复永不发生"的残留方向被这一层消掉了。
     *
     * <p><b>这个事务的成本要说清</b>：套在里面的除了那条 {@code pending_confirm} 的 UPDATE，
     * 还有一次 Mongo 往返<b>与一次同步的 WebSocket 写</b>（{@code WebSocketEventHub:86-92} 是
     * {@code synchronized (session) sendMessage}）。也就是说那一行的 X 锁会一直持有到对端的 TCP 背压过去——
     * 一个卡住的客户端能把锁按住一次写的时间。复核已确认这里没有环（{@link #openCard} 与
     * {@code MessageWriter#append} 都不在事务里，不会反过来等这把锁），所以这换回来的是<b>延迟</b>
     * 而不是死锁；把它读成"事务里别放 IO"的违反要连着这条一起读。
     *
     * <p>时序里每一处先后都在防一件具体的事：
     * <ul>
     *   <li><b>归属比两次</b>：查询里那个 {@code user_id} 条件是真库那道边界（不许撤，由 Task 11 在真库上钉），
     *       而它在这层不可观察；{@code uk_tool_call} 唯一 ⇒ 按 toolCallId 最多回一行 ⇒ Java 里再比一次
     *       那一行的 userId，这段逻辑被删掉时单测立刻红。</li>
     *   <li><b>认领之前先看状态</b>：不是 PENDING 就记 INFO 并返回——{@code AgentConfirmController}
     *       那句"重复提交同样返回成功"落在这里，而且必须排在读卡片之前，否则卡片文档已经不在的重复点
     *       会变成 404。它只是<b>提前退出</b>，不是幂等门：真并发仍然靠
     *       {@link PendingConfirmMapper#toTerminal} 的返回值，两条都要在。</li>
     *   <li><b>先读卡片再认领</b>：排队键取自那张卡片消息（{@link TaskQueue#enqueueConfirm} 的解释），
     *       而认领之后就没有"不改任何东西就能退回"的机会了；读不回来、或它带不出一个可用的 seq，
     *       就整条拒绝。</li>
     *   <li><b>入队排在改卡之前</b>：入队花的是真钱（模型再跑一轮），改卡只是显示。两者如今又在同一个
     *       事务里，"用户已经点了同意却被静默丢掉"这一类半状态不再有立足之地。</li>
     * </ul>
     *
     * <p>改卡那一步<b>不加 try/catch</b>：异常从这里传出去既是这次请求失败（端上会看见），也是回滚的信号
     * （Spring 对未检查异常默认回滚）——吞掉它就等于把那个事务拆开。回滚本身要真库上的第二次请求
     * 才看得见，mock 层钉不住，那条记账给 Task 11。
     *
     * @param userId     点的人，必须等于这条记录的归属人
     * @param toolCallId 框架的 {@code ToolUseBlock.id}
     * @param confirmed  true 同意，false 拒绝
     * @throws BizException 这条记录不存在、不属于这个人，或它指的那张卡片读不回来（三种都按"不存在"说，
     *                      哪一种都不外泄别人的账上有没有这个 id）
     * @throws org.springframework.dao.DataAccessException 账本或队列那一步没写成，整个事务回滚
     * @throws IllegalStateException 卡片改不出去（会话或那条消息不见了），同样把事务带回去
     */
    @Transactional
    public void decide(Long userId, String toolCallId, boolean confirmed) {
        PendingConfirm row = pendingMapper.selectOne(Wrappers.<PendingConfirm>lambdaQuery()
            .eq(PendingConfirm::getToolCallId, toolCallId)
            .eq(PendingConfirm::getUserId, userId));
        if (row == null || !userId.equals(row.getUserId())) {
            // 不区分"没这条"和"不是你的"：后者等于告诉调用方这个 id 存在于别人的账上。
            // SQL 里那个 user_id 条件是真库那道边界，这里这份是它在单测层唯一看得见的那一半——
            // uk_tool_call 唯一，所以回出来的最多一行，比它的 userId 就等于判归属。
            throw BizException.notFound("确认请求不存在");
        }
        if (!ConfirmStates.PENDING.equals(row.getStatus())) {
            // 重复提交的落点（见方法注释）：走到这里说明这条已经落定，一个字都不许再动。
            log.info("确认请求 {} 已是终态，忽略这次表态", toolCallId);
            return;
        }
        Document card = readCard(row);
        if (card == null) {
            // 账本有行而卡片读不回来：openCard 那两种残留（message_id 停在空串 / 消息已不在会话里），
            // 以及带不出排队键的那种（seq 缺失或不是数字）。
            // 都不许为它们现编一个排序键：端上没有卡可点，留着的意义就是让 Task 10 的回收器
            // 按 expires_at 作废它。
            throw BizException.notFound("确认请求不存在");
        }
        String to = confirmed ? ConfirmStates.ALLOWED : ConfirmStates.DENIED;
        if (pendingMapper.toTerminal(row.getId(), to, LocalDateTime.now()) == 0) {
            // 幂等门：与上面那次提前退出是两件事——并发里两条请求都可能带着 PENDING 读过来，
            // 谁把状态翻成终态谁才算赢，输的这条从这里返回。
            log.info("确认请求 {} 已是终态，忽略这次表态", toolCallId);
            return;
        }
        // readCard 已经保证 seq 是个 Number；这里不按 Long 强取——Document#getLong 是裸转型，
        // 读到 Int32 就 CCE，而那已经是认领之后，正是本方法要消灭的那类残留。
        taskQueue.enqueueConfirm(row, ((Number) card.get("seq")).longValue());
        messageWriter.updateAndPublish(row.getConversationId(), row.getMessageId(), withStatus(card, to));
    }

    /**
     * 作废这条会话里所有还挂着的授权：翻账本 + 置灰卡片，两件事，到此为止。
     *
     * <p><b>"整条会话一起收"这个语义只属于入队前那一条路径</b>：新消息进队列之前，这条会话里没答的卡
     * 都该收场。回收器<b>不许</b>走这一条，它只作废自己扫到的那几行（{@link #expireRow}）——同一会话里
     * 可以并存两张 {@code PENDING} 而它们的 {@code expires_at} 不同（一条回合同时挂两块之外还有这两条跨回合
     * 路径：①恢复回合不经过入队前这个钩子，答一张卡时框架把没答的兄弟卡重新挂起、复用老的那一行与老的
     * {@code expires_at}，而同一次恢复里模型还能再挂一张新卡；②这一问读 PENDING 与在跑那一轮写 PENDING
     * 之间有读-后-做的窗口），整组收会把还没到点的那张提前置灰，而作废不入队 ⇒ 那张卡什么都不会恢复。
     *
     * <p><b>不变式：任何普通回合的入队点都必须先调它</b>——{@code triggerType} 为
     * {@link TaskTrigger#USER} 的那一类，今天只有 {@code ConversationServiceImpl#appendUserMessage}
     * 一处（{@link TaskQueue#enqueue} 在全仓只有那一个调用点）。{@code TaskTrigger.TIMER} 与
     * {@code TaskTrigger.WEBHOOK} 已经声明但还没有入队点，等它们出现时同一条要求照用：
     * 先作废、再入队，顺序反了就是"用户发了条新消息，结果这一条和上一条都跑不了"。
     * 为什么必须在前：Task 3 之后普通回合开始前会按 (userId, sessionId) 清一次状态槽，
     * 槽一清，那条未决的 ASKING 就<b>静默</b>失效（不再是框架抛异常，所以没人会 notice），
     * 而账上还留着一条 {@code PENDING} 永远等不到应答 —— 那张卡此后每一笔都被 {@link #decide}
     * 当"已落定"退回。恢复任务也不用补：状态槽已经清了，跑回去也读不到挂起的调用。
     *
     * <p><b>作废不入队</b>（spec §4 与 Task 8/9 的裁定）：只翻账本、只改卡片。往队列里放一条
     * {@code CONFIRM} 任务造出来的正是 Task 9 实测到的那种"幽灵回复"——恢复回合的上下文里
     * 已经没有 ASKING，框架把确认信封当成一条空正文的 USER 消息，模型回一句没头没尾的话，
     * 而被"批准"的那次调用一次都没跑。
     *
     * <p>逐行 {@link PendingConfirmMapper#toTerminal} 认领，那是唯一的动作闸门：
     * 与用户同时表态时谁赢都行，但只有一个动作落地，落 0 行的这一条整条跳过（卡片也不许改，
     * 那一行已经是 ALLOWED/DENIED，把它改成 EXPIRED 就是说谎）。多实例并发扫同一行同理。
     *
     * <p>残留行（{@code message_id} 停在空串，{@link #openCard} 的失败形状）只翻账本，而且这条短路
     * 排在读卡片<b>之前</b>。要诚实说清它买的是什么：{@link #readCard} 里 {@code ObjectId.isValid}
     * 那道门同样挡得住空串，所以<b>少了这条短路并不会让 {@link MessageWriter#updateAndPublish} 抛出来</b>
     * （那条 fail-fast 挡在更后面，见下一段）。这一条买的是<b>日志说得准</b>——
     * 后面那句 INFO 讲的是"界面会留一张假待确认的卡"，而空串行按 {@code openCard} 的口径就是
     * "还没落成卡片"，给它记那句等于指着一个不存在的东西说它没置灰。
     * 唯一的例外要说在这儿：append 成功而回填那次 {@code updateById} 抛时，会话里<b>真有一张卡</b>，
     * 只是账本说不出它指向哪条消息——这一层没有任何线索可循，那张卡就留在"待确认"上，
     * 用户点它走的是 {@link #decide} 那句"确认请求不存在"。
     *
     * <p>非空白却读不回卡片（消息已不在会话里、或它带不出数字 {@code seq}）同样只翻账本 + 记一行 INFO，
     * 而且这是这里唯一一处"卡片改不出去"的正常出口：{@code updateAndPublish} 只在卡片被原样读回来之后
     * 才调用，所以它对空白/非法 id 与"消息不存在"那两条 fail-fast 都走不到，剩下的只有
     * "读到之后那一刻才不见"那一档——本仓没有任何删除消息或删除会话的代码路径。
     * 这里不复用 {@code readCard} 的"null = 不能表态"语义去判断<b>能不能作废</b>：那个 null 是为
     * 排队键服务的（恢复任务要按卡片消息的 seq 排序），作废用不上那个键，一条账本不该因为
     * 它的卡片形状不对就永远不作废。代价写在那行 INFO 里：界面会留下一张假 {@code PENDING}。
     *
     * <p>卡片按现值只改 status、不重算 fields（{@link #decide} 同一口径）：那份旧值快照就是用户
     * 本来要点头的东西。
     *
     * <p>不加事务：这一条走的是"每一行各自 CAS"，逐行独立、失败可续（{@code ConfirmReaper} 下一轮
     * 只会重新看见仍未决的那些，而已经翻成 {@code EXPIRED} 的行不回退）。
     *
     * <p><b>入队前那条路径是有 try 的</b>（与本轮之前那份注释相反，那条写错了）：调用方
     * {@code ConversationServiceImpl#appendUserMessage} 把这一问与 {@link TaskQueue#enqueue} 放进<b>同一个
     * 已有的 try</b> 里、排在 enqueue 之前，catch 负责留下一句"这两段之一抛的"再把异常原样传出去。
     * 不要用"同一个 MySQL，够不着"来解释它：这一问每行要碰 <b>Mongo 两次</b>（{@link #readCard} 的那一趟
     * {@code find}，与 {@code MessageWriter#updateAndPublish} 里那次 {@code findOneAndUpdate}——它对会话/
     * 消息不存在直接抛 {@code IllegalStateException}，驱动超时也照往上抛），而 {@code enqueue} 只碰 MySQL。
     * Mongo 抖动是活失败面。<b>但也不许改成在循环里 per-row catch</b>：那是把错误吞在热路径上，
     * 留下的正是一行"账本已终态、卡片还挂着待确认"而服务端一句可查的都没有——响亮失败、让客户端重试
     * 才是这条路径的收场（回收器那一侧的逐行 try 在 {@code ConfirmReaper} 里，不在这里）。
     *
     * @param conversationId 会话 id
     * @param userId         归属人；条件带着它，别替别人的会话清账
     * @return 真被作废的条数（翻动过账本的那些；卡片没能置灰的也算，账本说了算）
     */
    public int expireStale(String conversationId, Long userId) {
        List<PendingConfirm> stale = pendingMapper.selectList(Wrappers.<PendingConfirm>lambdaQuery()
            .eq(PendingConfirm::getConversationId, conversationId)
            .eq(PendingConfirm::getUserId, userId)
            .eq(PendingConfirm::getStatus, ConfirmStates.PENDING));
        int expired = 0;
        for (PendingConfirm row : stale) {
            if (expireRow(row)) {
                expired++;
            }
        }
        return expired;
    }

    /**
     * 逐行的那一段作废动作：两个入口共用的本体（CAS 认领 → 改卡片 → 改不出去时留一行 INFO）。
     *
     * <p>这是"作废一行"的<b>唯一</b>一份实现：{@link #expireStale} 循环调用它（入队前那条路径，整条会话
     * 一起收），{@code ConfirmReaper.sweep()} 对自己扫到的每一行调用它。抄两遍的话这两条迟早漂移，
     * 而漂移的方向一定是"某一边少了一个残留形状"。
     *
     * <p>回收器请用这一条而不是 {@link #expireStale}：判据必须是"这一行是不是它扫到的那一行"，
     * 否则一张 40 分钟后才到点的新卡会因为同会话里另一张 30 分钟到点的兄弟卡被提前置灰
     * （两条可达路径写在 {@link #expireStale} 的方法注释里）。
     *
     * <p>这里<b>没有 catch</b>，是刻意的：{@code updateAndPublish} 抛出去时调用方必须知道
     * （入队前那条路径要响亮失败让客户端重试；回收器那一侧的逐行 try 在 {@code ConfirmReaper} 里）。
     * 也不回退已经翻动的行——这一条没有事务，逐行 CAS 就是它的持久性单位。
     *
     * @param row 要作废的那一行（回收器扫到的、或按会话读出来的那一条）
     * @return {@code true} 表示这一行的账本由本次调用翻成 {@code EXPIRED}；
     *         {@code false} 表示它已经不在 PENDING（用户同时表了态、或另一台实例抢先），整条跳过
     */
    public boolean expireRow(PendingConfirm row) {
        // 与用户同时表态时谁赢都行，但只能有一个动作落地：toTerminal 返回 0 就整条跳过
        if (pendingMapper.toTerminal(row.getId(), ConfirmStates.EXPIRED, LocalDateTime.now()) == 0) {
            return false;
        }
        // 空串行不进去读卡片，也不记那句"没能置灰"：理由与那一档残留的形状见方法注释
        if (StrUtil.isBlank(row.getMessageId())) {
            return true;
        }
        Document card = readCard(row);
        if (card == null) {
            log.info("授权 {} 已作废但没能置灰那张卡：message_id={} 读不回卡片文档"
                + "（消息已不在会话里，或它带不出 seq）——端上会留下一张显示待确认的死卡，"
                + "点它会被 decide 按终态退回", row.getId(), row.getMessageId());
            return true;
        }
        messageWriter.updateAndPublish(row.getConversationId(), row.getMessageId(),
            withStatus(card, ConfirmStates.EXPIRED));
        return true;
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
     * <p>{@code seq} 也在这里一起认：它是恢复任务的排队键，而 {@code Document#getLong} 是裸转型，
     * 缺一个 seq 就让表态变成"账本终态、恢复没入队、卡片没改"。校验放在读的那一刻，调用方走的
     * 就是<b>认领之前</b>那条 notFound 分支，不必为回滚再加一层。
     *
     * @param row 账本行
     * @return 消息文档；{@code message_id} 是空串/非法 id、那条消息已经不在会话里、
     *         或它没带一个可当排队键用的数字 {@code seq} 时返回 null
     */
    private Document readCard(PendingConfirm row) {
        String messageId = row.getMessageId();
        if (!ObjectId.isValid(messageId)) {
            return null;
        }
        Document card = messageWriter.messages().find(eq("_id", new ObjectId(messageId))).first();
        return card != null && card.get("seq") instanceof Number ? card : null;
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
