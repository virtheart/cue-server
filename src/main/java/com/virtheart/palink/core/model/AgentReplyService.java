package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.agent.AgentPermissions;
import com.virtheart.palink.core.agent.AgentRunner;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.agent.SandboxCallContext;
import com.virtheart.palink.core.agent.SandboxToolFactory;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolUseBlock;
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
     * 跑一轮：取历史 → 带着 sandbox_* 工具跑 ReAct → 把正文写回会话 → 任务边界停沙盒。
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
     * @throws IllegalStateException 智能体不存在、模型没有产出正文，或框架报了挂起却没给出挂起的调用
     */
    @Override
    public void run(AgentTask task) {
        Agent agent = agentMapper.selectOne(Wrappers.<Agent>lambdaQuery()
            .eq(Agent::getId, task.getAgentId())
            .eq(Agent::getUserId, task.getUserId()));
        if (agent == null) {
            throw new IllegalStateException("智能体不存在或不属于该用户：" + task.getAgentId());
        }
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

        ModelRouter router = new ModelRouter(modelCatalog, modelFactory, callLogWriter,
            new CallContext(task.getUserId(), task.getAgentId(), task.getConversationId(), null, "AGENT_RUN"));
        Toolkit toolkit = toolFactory.forTask(agent,
            new SandboxCallContext(task.getAgentId(), task.getUserId(), task.getId(), task.getConversationId()));
        // 记忆的唯一权威是 Mongo 那 20 条，不是 store：store 是跨任务复用的单例，activateSlotForContext
        // 每次 call 都按 (userId, sessionId) 把上一回合存下的整段上下文读回来（ReActAgent.java:658-670），
        // 而下面传进去的历史是**追加**在它上面的（:1747 addToContext -> :2257-2261 contextMutable().addAll），
        // reasoning 再把整段上下文原样发给模型、不裁不封顶（:2305）——不清就是同一段对话每回合重喂一遍，
        // 条数随任务数单调增长。所以普通回合先清该键的状态：读回来是空的，Mongo 历史就是全部上下文，
        // 与换 store 之前"模型只看见最近 20 条"的口径一致。
        // Task 9 的恢复回合**必须在这条路上分叉、且不许清**：ToolUseBlock.state=ASKING 就活在这段
        // context 里（状态设在 :2856，恢复分支靠它 :1753-1757），清了授权卡片就再也无法送达。
        // 两者不会撞车：uk_agent_running 保证同一 Agent 同时只有一个 RUNNING 任务，
        // 普通回合与恢复回合不可能在同一会话上重叠。
        stateStore.delete(String.valueOf(task.getUserId()), task.getConversationId());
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
            // ①普通回合——上面那次 stateStore.delete 已经清空这一格，store 里读不到状态，框架才拿
            //   builder 给的这份 permissionContext 造 fresh state（ReActAgent.freshState:448-468），
            //   所以这张表每轮都是权威。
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

            Msg reply = reactAgent.call(messages, RuntimeContext.builder()
                .sessionId(task.getConversationId())
                .userId(String.valueOf(task.getUserId()))
                .build()).block(Duration.ofSeconds(clampReplyTimeoutSeconds(replyTimeoutSeconds)));

            // 挂起必须先认，赶在"模型没产出正文"那条断言之前：一次 ASKING 的回复本来就没有正文，
            // 顺序写反了就是把"正常等用户点头"记成任务失败。
            if (reply != null && reply.getGenerateReason() == GenerateReason.PERMISSION_ASKING) {
                List<ToolUseBlock> asking = reply.getContentBlocks(ToolUseBlock.class).stream()
                    .filter(block -> block.getState() == ToolCallState.ASKING).toList();
                if (asking.isEmpty()) {
                    // 框架说挂起了却没说挂的是哪个调用：卡片发不出去，用户永远等不到，
                    // 落成 FAILED 比静默"成功但没卡片"好
                    throw new IllegalStateException("PERMISSION_ASKING 但上下文里没有 ASKING 调用");
                }
                for (ToolUseBlock block : asking) {
                    confirmService.openCard(task, agent, block);
                }
                log.info("本轮挂起等确认 agent={} 卡片数={}", task.getAgentId(), asking.size());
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
