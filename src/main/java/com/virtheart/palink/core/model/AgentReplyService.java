package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ChatResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 用户发完消息后，让 Agent 真的回一句：取历史 → 调百炼 → 把回答写回同一个会话。
 *
 * <p>异步跑：思考型模型一句回答要十几到几十秒，POST 不能挂着这么久（移动端请求超时是 5s），
 * 所以这里发完就返回，回答以一条 {@code senderType=AGENT} 的消息落回会话，客户端按 seq 补齐就能看到。
 *
 * <p>调用走 {@link ModelRouter}，因此型号选择、并发位、降级和 cue_model_call_log 的 token 记录
 * 与探测接口完全同一条路——不存在"对话一套统计、探测另一套"。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentReplyService {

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
     * 四个线程够用：开发期并发会话数很小，而这里的目的只是"别占着 web 线程等模型"。
     * 真要横向扩展，该换的是任务队列 + 独立 worker，不是把线程数调大。
     */
    private final ExecutorService executor = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "agent-reply");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 排队生成回复。调用方不等它。
     */
    public void replyLater(String conversationId, Long agentId, Long userId) {
        executor.submit(() -> {
            try {
                reply(conversationId, agentId, userId);
            }
            catch (RuntimeException ex) {
                log.warn("Agent 回复失败，会话={} 智能体={}", conversationId, agentId, ex);
            }
        });
    }

    private void reply(String conversationId, Long agentId, Long userId) {
        Agent agent = agentMapper.selectOne(Wrappers.<Agent>lambdaQuery()
            .eq(Agent::getId, agentId)
            .eq(Agent::getUserId, userId));
        if (agent == null) {
            return;
        }
        List<Document> history = new ArrayList<>(messageWriter.messages()
            .find(new Document("conversationId", new org.bson.types.ObjectId(conversationId)))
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
            new CallContext(userId, agentId, conversationId, null, "AGENT_RUN"));
        List<ChatResponse> responses = router.stream(messages, List.of(), null)
            .collectList()
            .block(java.time.Duration.ofSeconds(REPLY_TIMEOUT_SECONDS));
        CallLogWriter.Outcome outcome = CallLogWriter.observe(responses);
        if (outcome == null || !outcome.hasContent()) {
            log.warn("Agent 没有产出正文，会话={} 智能体={}", conversationId, agentId);
            return;
        }
        messageWriter.append(conversationId, "AGENT", agentId, "TEXT", outcome.reply(), "FINAL");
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
