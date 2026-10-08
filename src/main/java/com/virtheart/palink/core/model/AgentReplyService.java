package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.agent.AgentRunner;
import com.virtheart.palink.core.agent.SandboxCallContext;
import com.virtheart.palink.core.agent.SandboxToolFactory;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.bson.types.ObjectId;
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
 */
@Service
@RequiredArgsConstructor
public class AgentReplyService implements AgentRunner {

    /** 带给模型的历史条数：再多上下文成本线性上涨，而对话式场景最近几轮就够。 */
    private static final int HISTORY_LIMIT = 20;

    /** 单次回答的等待上限，含思考时间。超了就放弃这一条回复，不重试。 */
    private static final long REPLY_TIMEOUT_SECONDS = 120;

    /** 一轮任务里最多的工具往返次数。超了就直接收尾：模型在沙盒里绕圈时，越早停越省 token。 */
    private static final int MAX_TOOL_ITERS = 4;

    private final MessageWriter messageWriter;

    private final AgentMapper agentMapper;

    private final ModelCatalog modelCatalog;

    private final ModelFactory modelFactory;

    private final CallLogWriter callLogWriter;

    private final SandboxToolFactory toolFactory;

    private final SandboxLifecycle sandboxLifecycle;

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
     * <p>预算一条线：{@code REPLY_TIMEOUT_SECONDS} 罩住的是<b>整圈</b> ReAct（最多
     * {@code MAX_TOOL_ITERS} 轮推理 + 每轮最多一次 exec，每次 exec 又能占满配置超时），
     * 另外 maxIters 到顶时框架会再追加一次"总结"模型调用。真出现常常顶到 120 秒的回答，
     * 调的是这里与沙盒超时两项，不是某一次模型调用。
     *
     * @param task 已置 RUNNING 的任务行
     * @throws IllegalStateException 智能体不存在，或模型没有产出正文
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
        // 会话消息由 ReActAgent 自己维护（defaultSessionId + stateStore）：每个任务一个内存 store，
        // 所以这里传进去的 messages 就是全部上下文，不存在"会话里还存着上一次任务的另一份历史"
        try (ReActAgent reactAgent = ReActAgent.builder()
            .name("palink-agent-" + agent.getId())
            // 系统提示词只从 builder 给：再塞一条 MsgRole.SYSTEM 进 messages 会在上下文里出现两份人设
            .sysPrompt(StrUtil.blankToDefault(agent.getSystemPrompt(), "你是 PA联界 的智能体。"))
            .model(router)
            .toolkit(toolkit)
            .maxIters(MAX_TOOL_ITERS)
            .defaultSessionId(task.getConversationId())
            .stateStore(new InMemoryAgentStateStore())
            .build()) {

            Msg reply = reactAgent.call(messages, RuntimeContext.builder()
                .sessionId(task.getConversationId())
                .userId(String.valueOf(task.getUserId()))
                .build()).block(Duration.ofSeconds(REPLY_TIMEOUT_SECONDS));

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
}
