package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.agent.AgentPermissions;
import com.virtheart.palink.core.agent.AgentRunner;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.agent.ConfirmStates;
import com.virtheart.palink.core.agent.SandboxCallContext;
import com.virtheart.palink.core.agent.SandboxToolFactory;
import com.virtheart.palink.core.agent.TaskTrigger;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.tool.Toolkit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 用户发完消息后，让 Agent 真的回一句：取历史 → 带着沙盒工具跑一轮 ReAct → 把回答写回同一个会话。
 *
 * <p>它不再自己排队：消息到达时只往 cue_task 里放一行（{@code ConversationServiceImpl}），
 * 由 {@code TaskPoller} 领取到之后调这里的 {@link #run(AgentTask)}。换掉"来一条消息就 submit 进线程池"
 * 的理由有两条：同 Agent 必须串行（1:1 沙盒不能被两个线程同时抢，spec §4），
 * 而且线程池里的任务重启就丢了，队列里的还在。
 *
 * <p>模型那一侧仍然是同步等结果：这一条路的"异步"由队列与轮询负责，runner 只管把一轮跑完。
 * 思考型模型一句回答要十几到几十秒，所以调用它的线程是轮询器的 worker，不是 web 线程。
 *
 * <p>调用走 {@link ModelRouter}，因此型号选择、并发位、降级和 cue_model_call_log 的 token 记录
 * 与探测接口完全同一条路——不存在"对话一套统计、探测另一套"。
 *
 * <p>沙盒是执行体自己的资源，跟着本方法的 {@code finally} 走（spec §3.3"任务结束即停"）：
 * {@code TaskPoller} 只管队列记账，不该知道沙盒存在。工具面（{@code sandbox_*} 四个）
 * 每个任务一个新实例，上下文在构造里绑定，模型伪造不了归属。
 *
 * <p><b>整圈预算不派生，只注入</b>（Ruling 62/65 的定论）：一条"合法"轮次的墙上上界 ≈ 最多
 * {@code MAX_TOOL_ITERS} 次 exec（每次可占满 {@code palink.sandbox.exec-timeout-seconds}，默认 60 秒）
 * 与最多 {@code MAX_TOOL_ITERS + 1} 次模型调用——四分钟起步，而默认预算仍是 120 秒，
 * 刻意<b>不</b>按那个上界重算。三条理由：①它是产品承诺（用户为一句回答等多久），
 * 不该跟着沙盒的运维旋钮 {@code exec-timeout-seconds} 漂（那个键调到 600 秒，派生出的预算就是 40 分钟）；
 * ②模型那一半没有本层持有的上界（{@code ModelRouter} 不限单次调用），"派生"出来的只会是一个
 * 看起来精确的错数；③要放宽的口子不是改常量，而是属性 {@code palink.agent.reply-timeout-seconds}（默认 120）。
 * 超时不是坏结局：轮询线程拿到 Reactor 的 "Timeout on blocking read"，任务落 FAILED，
 * 沙盒在 {@code finally} 里以空串停止——这一整条由回归测试钉住（约 1 秒的截止时间跑同一组断言）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentReplyService implements AgentRunner {

    /** 带给模型的历史条数：再多上下文成本线性上涨，而对话式场景最近几轮就够。 */
    private static final int HISTORY_LIMIT = 20;

    /**
     * 单次回答的等待上限（秒），含思考时间与全部工具往返。超了就放弃这一条回复，不重试。
     *
     * <p>可注入（Ruling 62/65），默认值<b>仍是 120</b>：一条真踩到它的轮次多半是模型在沙盒里绕圈，
     * 早停比让用户多等四分钟好；预算该不该重算的结论写在类注释里。字段初值只服务不经 Spring 的
     * 直接构造（单测），与注解默认值是同一个数。
     *
     * <p>0/负数<b>不许</b>原样传下去：那会让每一轮都在 0 秒处当场超时，而启动与运行日志里一个字都
     * 看不见。用的时候一律经 {@link #clampReplyTimeoutSeconds} 夹到 {@link #MIN_REPLY_TIMEOUT_SECONDS}
     * 秒（与 {@code Fabric8SandboxGateway.clampExecTimeout} 是同一种处置）。
     */
    @Value("${palink.agent.reply-timeout-seconds:120}")
    private long replyTimeoutSeconds = 120;

    /** 整圈预算的下限：0/负数一律夹到它，别让"每一轮都当场超时"变成没有日志的静默失败。 */
    static final long MIN_REPLY_TIMEOUT_SECONDS = 1L;

    /** 一轮任务里最多的工具往返次数。超了就直接收尾：模型在沙盒里绕圈时，越早停越省 token。 */
    private static final int MAX_TOOL_ITERS = 4;

    private final MessageWriter messageWriter;

    private final AgentMapper agentMapper;

    private final ModelCatalog modelCatalog;

    private final ModelFactory modelFactory;

    private final CallLogWriter callLogWriter;

    private final SandboxToolFactory toolFactory;

    private final SandboxLifecycle sandboxLifecycle;

    /** 跨任务复用的会话状态存储：授权挂起态要活到用户点卡片那一刻（Task 3）。 */
    private final AgentStateStore stateStore;

    /** 挂起那一半的去向：账本一行 + 会话里一张卡（Task 6）。 */
    private final ConfirmService confirmService;

    /**
     * 恢复回合的入口条件：CONFIRM 任务带着的 {@code pendingConfirmId} 指向哪条账本（Task 9）。
     * 读它必须带着 userId——本仓的归属口径见 {@code entity/Agent} 的类注释。
     */
    private final PendingConfirmMapper pendingMapper;

    /**
     * 跑一轮：读档案 → 分两条路取本轮输入（普通回合读历史、CONFIRM 任务读账本）→ 跑 ReAct
     * → 把正文写回会话 → 任务边界停沙盒。
     *
     * <p>两条路共用 {@link #drive}，区别只有三处（Task 9 分出来的）：
     * <ul>
     *   <li><b>本轮输入是什么</b>：普通回合是 {@code HISTORY_LIMIT} 条 Mongo 历史；
     *       恢复回合只有 {@link ConfirmService#resumeInput} 那一条确认信封。</li>
     *   <li><b>清不清会话状态槽</b>：普通回合清，恢复回合<b>绝不清</b>——被挂起那次调用的
     *       {@code ToolUseBlock.state=ASKING} 就活在那段上下文里，清了框架就配不上对，
     *       用户点的那次同意永远送不回去（Task 3 的裁定）。</li>
     *   <li><b>要不要先验一次挂起的调用还在不在</b>：只有恢复回合验
     *       （{@link #requireAskingCallStillPending}），因为"被批准的那次调用悄悄没跑"这件事
     *       只在这一条路上可能发生。</li>
     * </ul>
     *
     * <p>走 {@link ReActAgent} 而不是直接 {@code router.stream(messages, List.of(), null)}：
     * 后者不会执行任何工具（Task 9 之前 Agent 只会聊天，就是卡在这句话上）。
     *
     * <p>沙盒在 {@code finally} 里停：成功、失败、超时都停（spec §3.3"任务结束即停"）。
     * 先 {@code currentFor} 再 {@code release}——这一轮可能压根没用沙盒（纯聊天），
     * 释放动作不该顺手建出一个再停掉。
     *
     * <p>停止原因传的是<b>空串</b>（M10）：{@code cue_sandbox.stop_reason} 的约定是"空串 = 正常停止"，
     * 而"正常停止"的权威信号是终态 {@code RELEASED}（{@code released_at} 也落了）——传"任务结束"
     * 这种散文只会把那条约定顶掉，让运维再也分不清"谁停的"。非空的那一类留给回收器：
     * 它写进这一列的叙述正是"调用方的 finally 没跑成"的证据。
     *
     * <p>预算一条线：{@code replyTimeoutSeconds}（默认 120 秒，可注入）罩住的是<b>整圈</b> ReAct（最多
     * {@code MAX_TOOL_ITERS} 轮推理 + 每轮最多一次 exec，每次 exec 又能占满配置超时），
     * 另外 maxIters 到顶时框架会再追加一次"总结"模型调用。真出现常常顶到 120 秒的回答，
     * 调的是这里与沙盒超时两项，不是某一次模型调用；预算<b>不</b>按工具往返的上界重算（类注释）。
     *
     * <p>上下文只有一份：普通回合进 {@code ReActAgent} 之前先清该 (userId, sessionId) 键在 store 里
     * 的状态，模型看到的就是 {@code HISTORY_LIMIT} 条 Mongo 历史——恢复回合（Task 9）不能清，理由写在
     * 那一行上面。
     *
     * <p>挂起的那一轮不写正文：模型提议改自己的设定时，权限表把那次调用 park 住
     * （{@code GenerateReason.PERMISSION_ASKING}），这里把它交给 {@link ConfirmService} 落成
     * 账本一行 + 会话里一张卡就收尾。那是"正在等用户点头"，既不是失败也不是"跑完但没内容"，
     * 所以认挂起的那一段排在正文断言之前。
     *
     * @param task 已置 RUNNING 的任务行
     * @throws IllegalStateException 智能体不存在或不属于该用户；CONFIRM 任务挂的那条账本不见了、
     *                               或它那次挂起的调用已经不在这条会话的状态里；
     *                               模型没有产出正文；或框架报了挂起却没给出挂起的调用
     */
    @Override
    public void run(AgentTask task) {
        Agent agent = agentMapper.selectOne(Wrappers.<Agent>lambdaQuery()
            .eq(Agent::getId, task.getAgentId())
            .eq(Agent::getUserId, task.getUserId()));
        if (agent == null) {
            throw new IllegalStateException("智能体不存在或不属于该用户：" + task.getAgentId());
        }
        // 两条路只差"本轮输入是什么"与"清不清状态槽"，其余（builder、call、挂起、写回、finally）共用 drive。
        if (TaskTrigger.CONFIRM.equals(task.getTriggerType())) {
            resume(task, agent);
            return;
        }
        drive(task, agent, historyOf(task), false, null);
    }

    /**
     * 取本轮递给模型的历史：会话里最近 {@code HISTORY_LIMIT} 条，按 seq 升序
     * （Mongo 仍是展示与记忆的唯一权威，store 只是挂起态的容器）。
     *
     * @param task 当前任务
     * @return 递给 {@code ReActAgent.call} 的消息列表
     */
    private List<Msg> historyOf(AgentTask task) {
        List<Document> history = new ArrayList<>(messageWriter.messages()
            .find(new Document("conversationId", new ObjectId(task.getConversationId())))
            .sort(new Document("seq", -1))
            .limit(HISTORY_LIMIT)
            .into(new ArrayList<>()));
        Collections.reverse(history);

        List<Msg> messages = new ArrayList<>();
        for (Document row : history) {
            MsgRole role = "USER".equals(row.getString("senderType")) ? MsgRole.USER : MsgRole.ASSISTANT;
            messages.add(Msg.builder().role(role).textContent(textOf(row)).build());
        }
        return messages;
    }

    /**
     * 恢复一次被挂起的调用：读账本 → 确认那条挂起的调用还在状态里 → 把表态变成第二次
     * {@code call()} 的输入 → 交回框架走完。
     *
     * <p>用的档案是 {@link #run} 现读的那一份，不是当初发卡片时那份：{@code PersonaTools} 的 expect_*
     * 比对照旧要拿现在的库值，卡片里的 proposed 只负责"要写成什么"。
     *
     * <p>确认位<b>只认</b> {@link ConfirmStates#ALLOWED}。{@code ConfirmService#decide} 只在认领成功时
     * 才入队（Task 8 的裁定），所以账面本来只会出现 ALLOWED 与 DENIED；这句不写成"不是 DENIED 就算同意"，
     * 因为那会把一张没人表过态的卡（回收器写的 EXPIRED）当成同意放行。
     * DENIED 也交给框架走完：它自己往上下文里补一条 DENIED 的工具结果，Agent 看着那句拒绝继续推理，
     * <b>回的那一句解释就是本轮的产出</b>（复核者原话："DENIED 交给框架按拒绝走完"；spec §4.3 第二行）。
     * 不挂任何停止钩子：作废既然不入队，"作废的那一轮不该产生模型输出"这件事压根没有读者（addenda §1），
     * spec 原本要求的 {@code StopWhenAllDenied} 中间件因此被撤下，本类里没有那条分支，不是漏了。
     *
     * <p><b>"{@code resume()} 永远见不到 EXPIRED"这句是靠别处的行为才成立的</b>：它只在
     * Task 10 的 {@code expireStale} <b>不入队</b>的前提下才对（addenda §1 的裁定，本轮刚把计划与 spec
     * 改成与它一致）。回收器哪天入队，这条立刻可达、而且会造出下面那个"响亮失败"的任务。
     * 正因为这个前提在别的文件里，本层不把它当护栏——护栏是 {@link #requireAskingCallStillPending}
     * 那一次状态读，它坏了会自己响。
     *
     * <p><b>这一条路原先的口子已经由检查堵住</b>（I-2，Task 9 报告 §3 探针 A/B 记的两种收场）：
     * 用户等卡期间又发了一条消息时，那个普通回合会把状态槽清掉（Task 3 的裁定：挂起的调用随之失效），
     * 而他事后仍能点那张还没作废的卡——{@code decide} 只看账本状态，认领得到 PENDING 行，
     * CONFIRM 任务照旧入队。以前这里有两种收场：中间那个回合没再挂起时框架走普通分支，把只有元数据的
     * 信封当成一条空正文的 USER 消息追加进上下文再问模型（{@code ReActAgent.java:1743-1749}）——
     * 工具一次都没跑、账本写着 ALLOWED、会话里多一句用户没要的回复，三头都是静默的；
     * 中间那个回合又挂起过新卡时框架按 id 配不上对，抛
     * {@code ConfirmResult references non-ASKING tool call ID}（{@code ReActAgent.java:1885-1890}）。
     * 现在两种都在递回框架<b>之前</b>被同一句 {@link IllegalStateException} 挡住，任务落 FAILED，
     * 日志自己说清是哪一次调用不见了。
     * <b>它挡的是这一层能看见的症状，不是根因</b>：根因那一条不变式（"任何普通回合的入队点都要先作废
     * 这条会话的未决"）写在 {@code ConfirmService#expireStale} 与 {@code #expireRow} 的方法注释里，
     * 今天唯一的入队点 {@code ConversationServiceImpl#appendUserMessage} 已经接上；
     * {@code TaskTrigger.TIMER} / {@code WEBHOOK} 还没有入队点，出现时必须照那两句接。
     *
     * @param task  triggerType=CONFIRM 的任务
     * @param agent 当前档案
     * @throws IllegalStateException 挂的那条记录不见了，或它不属于这个人，
     *                               或它那次挂起的调用已经不在这条会话的状态里
     */
    private void resume(AgentTask task, Agent agent) {
        // 归属跟着读：本仓的口径是"归属是服务层做隔离用的内部条件，任何一条读写都要带着它"
        // （见 entity/Agent 的类注释）。SQL 里那个条件是真库那道边界（Task 11 钉），
        // 但它在这一层不可观察：MyBatis-Plus 把列名与参数推迟到渲染 SQL 时才取，删掉它整套单测照样绿
        // （Task 5、Task 8 撞的是同一面墙）。所以 Java 侧再比一次——这一半是本层钉得住的：
        // 桩把别人那一行递过来时必须停下。不停下的代价不是读到别人的旧值那么简单：
        // 这条恢复任务会拿着别人那次挂起的调用（工具名与参数都在 proposed 里）
        // 在自己的会话上跑，卡片与账本都记到别人头上。
        // "没这条行"与"不是你的行"合写成一条异常（派发补充 §5：不为两种情形造两个分支），
        // 但两个坐标都给出来，排查时分得清是那条行不见了，还是它压根不属于这个人。
        PendingConfirm row = pendingMapper.selectOne(Wrappers.<PendingConfirm>lambdaQuery()
            .eq(PendingConfirm::getId, task.getPendingConfirmId())
            .eq(PendingConfirm::getUserId, task.getUserId()));
        if (row == null || !task.getUserId().equals(row.getUserId())) {
            throw new IllegalStateException("要恢复的确认请求不见了：id=" + task.getPendingConfirmId()
                + " user=" + task.getUserId());
        }
        boolean confirmed = ConfirmStates.ALLOWED.equals(row.getStatus());
        log.info("恢复挂起的调用 pending={} 工具={} 状态={} 确认={}",
            row.getId(), row.getToolName(), row.getStatus(), confirmed);
        drive(task, agent, List.of(confirmService.resumeInput(row, confirmed)), true, row.getToolCallId());
    }

    /**
     * 跑一轮 ReAct：挂起就发卡片并结束，产出正文就写回。
     *
     * <p>{@code finally} 罩住的是<b>整段</b>本轮，清状态槽那一步也在里面（Task 3 复核留下的账：
     * 它曾经在 guard 之外，store 抛异常就绕过了"任务边界停沙盒"）。挪进来不改变顺序，也不改变语义：
     * builder 与 {@code build()} 都不读状态（{@code build()} 只是把 store 存进字段，
     * ReActAgent.java:346；真正的读在每次 call 的 {@code activateSlotForContext}，:647-699），
     * 所以"先清后 call"照旧成立。
     *
     * @param task       当前任务
     * @param agent      本轮开头读到的档案
     * @param input      递给框架的消息：普通回合是那 20 条历史，恢复回合只有确认信封一条
     * @param resumeTurn 是不是恢复回合——只有<b>不是</b>恢复回合时才清会话状态槽
     * @param askingToolCallId 恢复回合要恢复的那次调用 id（{@link PendingConfirm#getToolCallId()}）：
     *                       它让 {@link #requireAskingCallStillPending} 能在递信封给框架<b>之前</b>验一次；
     *                       普通回合传 {@code null}，那一条检查整个跳过
     */
    private void drive(AgentTask task, Agent agent, List<Msg> input, boolean resumeTurn,
                       String askingToolCallId) {
        ModelRouter router = new ModelRouter(modelCatalog, modelFactory, callLogWriter,
            new CallContext(task.getUserId(), task.getAgentId(), task.getConversationId(), null, "AGENT_RUN"));
        Toolkit toolkit = toolFactory.forTask(agent,
            new SandboxCallContext(task.getAgentId(), task.getUserId(), task.getId(), task.getConversationId()));
        try (ReActAgent reactAgent = ReActAgent.builder()
            .name("palink-agent-" + agent.getId())
            // 系统提示词只从 builder 给：再塞一条 MsgRole.SYSTEM 进上下文会出现两份人设。
            // 自我设定那一段由 PersonaPrompt 拼在同一份里——它是契约文本，不该由这里另起一段逻辑凑。
            .sysPrompt(PersonaPrompt.systemPromptOf(agent))
            .model(router)
            .toolkit(toolkit)
            .maxIters(MAX_TOOL_ITERS)
            .defaultSessionId(task.getConversationId())
            // 权限表每个任务带同一张，且两条路各自都成立：
            // ①普通回合——下面那次 stateStore.delete（排在 call 之前）已经清空这一格，store 里读不到
            //   状态，框架才拿 builder 给的这份 permissionContext 造 fresh state
            //   （ReActAgent.freshState:448-468），所以这张表每轮都是权威。
            // ②恢复回合（Task 9，不清状态）——加载出来的 AgentState.permission_context 会顶掉 builder
            //   的值（loadOrCreateAgentStateForSlot:432-436 命中即返回持久态，引擎用的是
            //   loaded.getPermissionContext()，:687），于是它沿用挂起那一轮存进库里的同一张表。
            // 因此规则要首次就写全：漏一条 ALLOW，沙盒工具在默认 ASK（PermissionEngine:198-201）下
            // 会挂起等一张还没有的卡片，而这张表一旦落库，恢复回合就一直是库里那份。
            .permissionContext(AgentPermissions.forTask())
            // 同一个单例：HITL 挂起时框架把 ASKING 态写进这里，几分钟后另一个任务从同一 key 读回
            // （键是 userId + sessionId，见 defaultSessionId 与 RuntimeContext）。
            .stateStore(stateStore)
            .build()) {

            // 记忆的唯一权威是 Mongo 那 20 条，不是 store：store 是跨任务复用的单例，activateSlotForContext
            // 每次 call 都按 (userId, sessionId) 把上一回合存下的整段上下文读回来（ReActAgent.java:658-670），
            // 而传进去的历史是**追加**在它上面的（:1747 addToContext -> :2257-2261 contextMutable().addAll），
            // reasoning 再把整段上下文原样发给模型、不裁不封顶（:2305）——不清就是同一段对话每回合重喂一遍，
            // 条数随任务数单调增长。所以普通回合先清该键的状态：读回来是空的，Mongo 历史就是全部上下文，
            // 与换 store 之前"模型只看见最近 20 条"的口径一致。
            // 恢复回合**不许清**（resumeTurn 这个参数存在的唯一理由，Task 3 的裁定原文）：
            // ToolUseBlock.state=ASKING 就活在这段 context 里（状态设在 :2856，恢复分支靠它 :1751-1757），
            // 清了授权卡片就再也无法送达。取而代之的是**先验一次它还在**（askingToolCallId 那条检查，
            // I-2）——两件事都排在本 guard 之内、call 之前：Task 3 复核留下的那条要求说的就是"本轮任何
            // 会抛的动作都不许绕过 finally 里那句停沙盒"，把检查放在 drive 之外等于又开一个漏沙盒的口子。
            // 两者不会撞车：uk_agent_running 保证同一 Agent 同时只有一个 RUNNING 任务，
            // 普通回合与恢复回合不可能在同一会话上重叠。
            if (resumeTurn) {
                requireAskingCallStillPending(task, askingToolCallId);
            } else {
                stateStore.delete(String.valueOf(task.getUserId()), task.getConversationId());
            }

            Msg reply = reactAgent.call(input, RuntimeContext.builder()
                .sessionId(task.getConversationId())
                .userId(String.valueOf(task.getUserId()))
                .build()).block(Duration.ofSeconds(clampReplyTimeoutSeconds(replyTimeoutSeconds)));

            // 挂起必须先认，赶在"模型没有产出正文"那条断言之前：一次 ASKING 的回复本来就没有正文，
            // 顺序写反了就是把"正常等用户点头"记成任务失败。
            if (handleAsking(task, agent, reply)) {
                return;
            }

            String text = reply == null ? null : reply.getTextContent();
            if (StrUtil.isBlank(text)) {
                // 原来这里是 log.warn 后 return：任务会落 SUCCEEDED，等于"跑完但没内容"被记成成功
                throw new IllegalStateException("模型没有产出正文");
            }
            messageWriter.append(task.getConversationId(), "AGENT", task.getAgentId(), "TEXT", text, "FINAL");
        }
        finally {
            // 先查再停：这一轮可能没用过沙盒，release 不该顺手建出一个（acquire）再停掉
            Sandbox sandbox = sandboxLifecycle.currentFor(task.getAgentId());
            if (sandbox != null) {
                sandboxLifecycle.release(sandbox, "");
            }
        }
    }

    /**
     * 恢复回合的前置检查（<b>粗筛</b>）：账本里那次挂起的调用还得在这条会话的持久状态里被认成挂起态，
     * 即 {@code context} 里存在一条 {@link ToolCallState#ASKING} 的同 id 块。
     *
     * <p>为什么这一句必须是<b>一条会响的检查</b>而不是注释（I-2）：把确认信封递给框架之后，
     * "上下文里还留着那条 ASKING 调用"就不再是任何人的前提，而是框架某一条分支的入口条件
     * （{@code ReActAgent.java:1743-1749} 与 {@code :1751-1757} 的岔口）。它不成立时两种收场都坏：
     * 上下文里没有 ASKING 也没有待跑工具时，框架走普通分支，把那封只有元数据的信封当成一条
     * <b>空正文的 USER 消息</b>追加进上下文再问模型——被批准的调用一次都没跑、账本写着 ALLOWED、
     * 会话里多一句用户没要的话；槽里换成了别的 ASKING 时，框架按 id 配不上对，抛
     * {@code ConfirmResult references non-ASKING tool call ID}（{@code ReActAgent.java:1885-1890}）。
     * 前者最坏：三个信号全是静默的。检查放在这里、放在框架之前，<b>这两种</b>收场都收敛成同一句失败。
     *
     * <p><b>但它挡得住的只有那两种，判据与框架那条门并不重合</b>：别把它当等价物。
     * 这里问的是"上下文里<b>任何位置</b>有没有一条这个 id 的 ASKING 块"（整段 context 全扫），
     * 而框架真正的门窄两个轴向——{@code askingToolCalls()} 只看<b>最后一条 assistant 消息</b>
     * （{@code ReActAgent.java:3954-3966}），{@code getPendingToolUseIds()} 还要求那块<b>尚没有对应的
     * {@code ToolResultBlock}</b>（{@code :2158-2173}）。于是有一种形状过得了本粗筛、却正好落回
     * 它本要挡的那句幽灵回复：<b>同一条调用被恢复第二次</b>。被拒绝的确认只往上下文里补一条 DENIED
     * 结果、把那块的状态留在 ASKING（{@code applyConfirmResults}，{@code :1990-1999}），
     * 第二次恢复时那个 id 已经没有"待跑"资格了 ⇒ {@code :1743-1749} 走普通分支。
     * 今天这条形状不可达，而兜住它的<b>不是这里</b>，是别的文件里那道闸：{@code ConfirmService#decide}
     * 靠 {@link PendingConfirmMapper#toTerminal} 认领，终态行认领不到 ⇒ 第二次表态压根入不了队
     * （普通回合清槽也会让 ASKING 整体消失）。
     * 本层<b>刻意不把谓词收窄成框架那两个轴</b>——那等于把框架的内部结构抄进我们的代码，
     * 它一升级就烂；粗筛该负的责任就是说清自己挡得住什么、剩下的那一格由谁挡。
     *
     * <p>它防的是<b>症状</b>，不是根因。真正会让挂起态消失的是"卡片还 PENDING 时又来了一个普通回合"
     * （Task 3 的裁定：那个回合清状态槽，挂起的调用随之失效）——收口的位置在"每个入队点入队前先作废"
     * 那一侧，那条不变式现在由 {@code ConfirmService#expireStale}（入队前整条会话一起收）与
     * {@code #expireRow}（回收器只作废扫到的那几行）的方法注释承接，唯一的入队点
     * {@code ConversationServiceImpl#appendUserMessage} 已经接上。本层不知道入队那一步，而
     * {@code TaskTrigger.TIMER} / {@code WEBHOOK} 还没有入队点：一条寄在别的文件某一行调用位置上的保证，
     * 这里不收。
     *
     * <p>读的是本仓已经在用的公开口子 {@link AgentStateStore#getVersioned}（三个坐标与框架写的、
     * spy store 那组断言钉的是同一套：userId 取字符串、sessionId 就是会话 id、状态项名
     * {@code agent_state}），不解析 {@code agentscope_sessions.state_data} 那种框架自有键。
     * 这一次读只在恢复回合发生，代价是一格按主键的读，与它挡掉的那句幽灵回复比不值一提。
     *
     * @param task       当前任务（提供 store 的两个坐标）
     * @param toolCallId 账本里那次挂起的调用 id；它不在状态里（含状态槽整个不见）时同样按"不在"算
     * @throws IllegalStateException 粗筛认定这条调用不在挂起集合里（状态槽整个不见、或槽里换成别的 id）；
     *                               它<b>不等于</b>框架那条门的判据——同一调用的二次恢复能过这里，
     *                               那一格由 {@code ConfirmService#decide} 的
     *                               {@link PendingConfirmMapper#toTerminal} 挡
     */
    private void requireAskingCallStillPending(AgentTask task, String toolCallId) {
        AgentState persisted = stateStore.getVersioned(String.valueOf(task.getUserId()),
            task.getConversationId(), "agent_state", AgentState.class).value();
        List<Msg> context = persisted == null ? List.of() : persisted.getContext();
        boolean stillAsking = context.stream()
            .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
            .anyMatch(block -> block.getState() == ToolCallState.ASKING
                && Objects.equals(toolCallId, block.getId()));
        if (!stillAsking) {
            // 文案要能自己说清"什么不见了"：TaskPoller 落 FAILED 时日志里只有这一句是线索
            throw new IllegalStateException("挂起的调用已不在这条会话的状态里：id=" + toolCallId);
        }
    }

    /**
     * 认这一轮是不是停在"等用户点头"上；是就把每个挂起的调用交给 {@link ConfirmService} 落成卡片。
     *
     * <p>发卡片前先<b>重读一次档案</b>：恢复回合正好会撞上旧值过期——批准 ⇒ {@code PersonaTools} 真写了
     * {@code cue_agent} ⇒ 模型再提一次 ⇒ 手上那份还是 {@code run()} 开头读的，卡片上的旧值就是过期的，
     * 等于让用户点头一件已经改掉的事（Task 6 写在 {@code ConfirmService#openCard} 的
     * {@code @param agent} 上的验收条件）。读不到（档案被删）就退回手上那一份并在日志里说清：
     * 欠着用户的卡片不能因为读不到旧值就发不出去。多出来的这一次 select 只在挂起回合发生，
     * 卡片是稀有事件，值这个钱。
     *
     * <p><b>"每一个 ASKING 块开一张卡"这条循环是 I-3 的现场</b>：一条回合同时挂两块、用户只点了其中
     * 一块时，框架把没被应答的那块重新停在 ASKING 上再交回这里（{@code extractPendingToolCalls()}
     * 仍留着它，{@code ReActAgent.java:2718}、{@code :3892-3902}；而 {@code actingStream} 只在
     * pending 为空时才 {@code runToolBatch}，{@code :2861-2864}——所以连已批准那一块也没跑）。
     * 这里于是会对<b>已经有账本行</b>的那次调用再调一次 {@code openCard}：兜住的动作在
     * {@link ConfirmService#openCard} 那一侧（按 tool_call_id 复用已有行，不重插、不重发卡片），
     * 本轮的收场仍是"等用户表态"。<b>这是兜住，不是终态设计</b>："答一张卡是否该把整批挂起调用
     * 一起答掉"（以及被批准那一块为什么这一轮仍然没执行）是控制器留给最终复核的多卡语义决定，
     * 不在这里顺手改。
     *
     * @param task  当前任务
     * @param agent 本轮开头读到的档案（重读失败时兜底用它）
     * @param reply 框架这一轮的返回
     * @return 这一轮是不是停在"等用户点头"上
     * @throws IllegalStateException 框架承认起了却没给出挂起的是哪个调用
     */
    private boolean handleAsking(AgentTask task, Agent agent, Msg reply) {
        if (reply == null || reply.getGenerateReason() != GenerateReason.PERMISSION_ASKING) {
            return false;
        }
        List<ToolUseBlock> asking = reply.getContentBlocks(ToolUseBlock.class).stream()
            .filter(block -> block.getState() == ToolCallState.ASKING).toList();
        if (asking.isEmpty()) {
            // 框架说挂起了却没说挂的是哪个调用：卡片发不出去，用户永远等不到，
            // 落成 FAILED 比静默"成功但没卡片"好
            throw new IllegalStateException("PERMISSION_ASKING 但上下文里没有 ASKING 调用");
        }
        Agent current = currentProfile(task, agent);
        for (ToolUseBlock block : asking) {
            confirmService.openCard(task, current, block);
        }
        log.info("本轮挂起等确认 agent={} 卡片数={}", task.getAgentId(), asking.size());
        return true;
    }

    /**
     * 发卡片前按 {@code (id, userId)} 重读一次档案，取此刻的旧值。
     *
     * @param task  当前任务（归属条件用它的 userId）
     * @param agent 本轮开头读到的那一份，读不到时退回它
     * @return 此刻库里的档案；那一行已经不见了时返回 {@code agent}
     */
    private Agent currentProfile(AgentTask task, Agent agent) {
        Agent fresh = agentMapper.selectOne(Wrappers.<Agent>lambdaQuery()
            .eq(Agent::getId, agent.getId())
            .eq(Agent::getUserId, task.getUserId()));
        if (fresh == null) {
            log.warn("卡片沿用本轮开头的档案：cue_agent 这一行读不到了 agent={} user={}",
                agent.getId(), task.getUserId());
            return agent;
        }
        return fresh;
    }

    /**
     * 消息正文。非文本类型的 content 是一段 JSON，原样给模型看，
     * 它至少知道"用户发了一张图"而不是看到一个空串。
     */
    private String textOf(Document row) {
        String content = StrUtil.nullToEmpty(row.getString("content"));
        if (!"TEXT".equals(row.getString("type"))) {
            return "[" + row.getString("type") + "] " + content;
        }
        return content;
    }

    /**
     * 把预算夹到合法下界：0/负数原样进 {@code block(..)} 时每一轮都在 0 秒处当场超时，
     * 而日志里一个字都看不见——运维只会看见"这个模型怎么每次都超时"。
     *
     * @param timeoutSeconds 配置（或测试口子）给的秒数
     * @return 不小于 {@link #MIN_REPLY_TIMEOUT_SECONDS} 的值
     */
    static long clampReplyTimeoutSeconds(long timeoutSeconds) {
        return Math.max(MIN_REPLY_TIMEOUT_SECONDS, timeoutSeconds);
    }

    /**
     * 测试口子：把整圈截止时间收到秒级，用同一组断言跑"超时之后状态正确"（Ruling 65）。
     * 全预算那条会真等两分钟，裸套件不为它付这个账；生产里调预算走属性，不走这里。
     */
    void replyTimeoutSeconds(long seconds) {
        this.replyTimeoutSeconds = seconds;
    }
}
