package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.agent.AgentRunner;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ChatResponse;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 用户发完消息后，让 Agent 真的回一句：取历史 → 调百炼 → 把回答写回同一个会话。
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
 */
@Service
@RequiredArgsConstructor
public class AgentReplyService implements AgentRunner {

    /** 带给模型的历史条数：再多上下文成本线性上涨，而对话式场景最近几轮就够。 */
    private static final int HISTORY_LIMIT = 20;

    /** 单次回答的等待上限，含思考时间。超了就放弃这一条回复，不重试。 */
    private static final long REPLY_TIMEOUT_SECONDS = 120;

    private final MessageWriter messageWriter;

    private final AgentMapper agentMapper;

    private final ModelCatalog modelCatalog;

    private final ModelFactory modelFactory;

    private final CallLogWriter callLogWriter;

    /**
     * 跑一轮回复：取历史 → 调模型 → 把回答写回同一个会话。
     *
     * <p>它由 {@code TaskPoller} 在领取到任务之后调用，不再自己排队——排队这件事属于 cue_task（spec §4）：
     * 同 Agent 串行、跨 Agent 互不影响，而且重启之后队列里的任务还在，线程池里的会丢。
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
        if (StrUtil.isNotBlank(agent.getSystemPrompt())) {
            messages.add(Msg.builder().role(MsgRole.SYSTEM).textContent(agent.getSystemPrompt()).build());
        }
        for (Document row : history) {
            MsgRole role = "USER".equals(row.getString("senderType")) ? MsgRole.USER : MsgRole.ASSISTANT;
            messages.add(Msg.builder().role(role).textContent(textOf(row)).build());
        }

        ModelRouter router = new ModelRouter(modelCatalog, modelFactory, callLogWriter,
            new CallContext(task.getUserId(), task.getAgentId(), task.getConversationId(), null, "AGENT_RUN"));
        List<ChatResponse> responses = router.stream(messages, List.of(), null)
            .collectList()
            .block(Duration.ofSeconds(REPLY_TIMEOUT_SECONDS));
        CallLogWriter.Outcome outcome = CallLogWriter.observe(responses);
        if (outcome == null || !outcome.hasContent()) {
            // 原来这里是 log.warn 后 return：任务会落 SUCCEEDED，等于"跑完但没内容"被记成成功
            throw new IllegalStateException("模型没有产出正文");
        }
        messageWriter.append(task.getConversationId(), "AGENT", task.getAgentId(), "TEXT", outcome.reply(), "FINAL");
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
