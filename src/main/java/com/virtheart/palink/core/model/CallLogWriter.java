package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.virtheart.palink.entity.ModelCallLog;
import com.virtheart.palink.mapper.ModelCallLogMapper;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ModelHttpException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 把一次尝试写成一行 cue_model_call_log。
 *
 * <p>失败也要写：只有成功行的表统计不出失败率，也回答不了"为什么这次降级到了 3 号型号"。
 *
 * <p>写日志失败绝不让用户的调用跟着失败——这里吞异常并打 WARN，宁可少一行账，不可多一个错误。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CallLogWriter {

    /** 成功：拿到了正文。 */
    public static final String STATUS_SUCCESS = "SUCCESS";

    /** 供应商侧报错，或返回了但没有正文。 */
    public static final String STATUS_UPSTREAM_ERROR = "UPSTREAM_ERROR";

    /** 超时。 */
    public static final String STATUS_TIMEOUT = "TIMEOUT";

    /** 没发出请求就被调度拒绝，典型原因是并发位已满。 */
    public static final String STATUS_REJECTED = "REJECTED";

    private final ModelCallLogMapper modelCallLogMapper;

    /**
     * 一次尝试的结果：什么时候开始、看到了什么响应、有没有异常、首字多久。
     */
    public record Attempt(int attemptNo, LocalDateTime startTime, List<ChatResponse> seen, Throwable error,
                          Long firstTokenMs) {
    }

    /**
     * 流结束后从若干 ChatResponse 里读出的事实。
     *
     * @param usage 最后一个带 usage 的响应里的计数；流式时通常只有末块带
     */
    public record Outcome(String requestId, String reply, int toolUseCount, String finishReason, ChatUsage usage,
                          Map<String, Object> providerMetadata) {

        public boolean hasContent() {
            return reply != null && !reply.isEmpty();
        }
    }

    /**
     * 记录一次尝试（成功或失败）。
     */
    public void write(ModelCatalog.Callable callable, CallContext ctx, Attempt attempt, List<Msg> messages,
                      String optionsSnapshot) {
        try {
            modelCallLogMapper.insert(row(callable, ctx, attempt, messages, optionsSnapshot));
        }
        catch (RuntimeException ex) {
            log.warn("写模型调用日志失败，型号={} 场景={}", callable.config().getModelCode(), ctx.scene(), ex);
        }
    }

    /**
     * 请求没发出去（并发位已满）也记一行，否则"选不到型号"这件事在库里是隐形的。
     */
    public void writeRejected(ModelCatalog.Callable callable, CallContext ctx, int attemptNo, String reason) {
        ModelCallLog row = base(callable, ctx, attemptNo, List.of(), null, LocalDateTime.now());
        row.setStatus(STATUS_REJECTED);
        row.setErrorType("ConcurrencyFull");
        row.setErrorMsg(reason);
        try {
            modelCallLogMapper.insert(row);
        }
        catch (RuntimeException ex) {
            log.warn("写模型拒绝日志失败，型号={}", callable.config().getModelCode(), ex);
        }
    }

    /**
     * 汇总一段流里看到的所有响应块。
     *
     * @return 一个都没看到时返回 null——那是"没有任何响应"，与"有响应但没正文"是两件事
     */
    public static Outcome observe(List<ChatResponse> responses) {
        if (responses == null || responses.isEmpty()) {
            return null;
        }
        StringBuilder reply = new StringBuilder();
        String requestId = null;
        String finishReason = null;
        ChatUsage usage = null;
        int toolUseCount = 0;
        Map<String, Object> metadata = new HashMap<>();
        for (ChatResponse response : responses) {
            if (requestId == null && StrUtil.isNotBlank(response.getId())) {
                requestId = response.getId();
            }
            List<ContentBlock> blocks = response.getContent();
            if (blocks != null) {
                for (ContentBlock block : blocks) {
                    if (block instanceof TextBlock text) {
                        reply.append(StrUtil.emptyIfNull(text.getText()));
                    }
                    else if (block instanceof ToolUseBlock) {
                        toolUseCount++;
                    }
                }
            }
            if (response.getMetadata() != null) {
                metadata.putAll(response.getMetadata());
            }
            if (response.getUsage() != null) {
                usage = response.getUsage();
            }
            if (StrUtil.isNotBlank(response.getFinishReason())) {
                finishReason = response.getFinishReason();
            }
        }
        return new Outcome(requestId, reply.toString(), toolUseCount, finishReason, usage, metadata);
    }

    private ModelCallLog row(ModelCatalog.Callable callable, CallContext ctx, Attempt attempt, List<Msg> messages,
                             String optionsSnapshot) {
        ModelCallLog log = base(callable, ctx, attempt.attemptNo(), messages, optionsSnapshot, attempt.startTime());
        log.setFirstTokenMs(attempt.firstTokenMs());
        if (attempt.error() != null) {
            applyFailure(log, attempt.error(), attempt.startTime());
        }
        else {
            applyOutcome(log, observe(attempt.seen()), attempt.startTime());
        }
        return log;
    }

    /**
     * 与结果无关的那半行：归属、快照、计数。
     */
    private ModelCallLog base(ModelCatalog.Callable callable, CallContext ctx, int attemptNo, List<Msg> messages,
                              String optionsSnapshot, LocalDateTime startTime) {
        ModelCallLog row = new ModelCallLog();
        row.setUserId(ctx.userId());
        row.setAgentId(ctx.agentId());
        row.setConversationId(ctx.conversationId());
        row.setMessageId(ctx.messageId());
        row.setScene(ctx.scene());
        row.setAttemptNo(attemptNo);
        row.setModelConfigId(callable.config().getId());
        row.setProvider(callable.config().getProvider());
        row.setModelCode(callable.config().getModelCode());
        row.setStream(callable.config().getStream());
        row.setOptionsSnapshot(optionsSnapshot);
        row.setInputMsgCount(messages == null ? 0 : messages.size());
        row.setInputChars(charsOf(messages));
        row.setStartTime(startTime);
        return row;
    }

    private void applyOutcome(ModelCallLog row, Outcome outcome, LocalDateTime startTime) {
        row.setLatencyMs(elapsedMs(startTime));
        if (outcome == null) {
            row.setStatus(STATUS_UPSTREAM_ERROR);
            row.setErrorType("EmptyResponse");
            row.setErrorMsg("模型没有任何响应");
            return;
        }
        row.setRequestId(outcome.requestId());
        row.setFinishReason(outcome.finishReason());
        row.setToolUseCount(outcome.toolUseCount());
        if (!outcome.providerMetadata().isEmpty()) {
            row.setMetadata(JSONUtil.toJsonStr(outcome.providerMetadata()));
        }
        ChatUsage usage = outcome.usage();
        if (usage != null) {
            row.setInputTokens(usage.getInputTokens());
            row.setOutputTokens(usage.getOutputTokens());
            row.setCachedTokens(usage.getCachedTokens());
            row.setTotalTokens(usage.getTotalTokens());
            // ChatUsage.getTime() 的单位是秒
            row.setProviderTimeMs(Math.round(usage.getTime() * 1000));
            // 思考链 token 这一层拿不到：ChatUsage 只有 input/output/cached/total 四个计数，
            // 百炼响应里的 completion_tokens_details.reasoning_tokens 没被框架透出来，所以该列留空而不是猜一个。
        }
        if (outcome.hasContent()) {
            row.setStatus(STATUS_SUCCESS);
        }
        else {
            // 实测思考型模型会出现 200 + finish_reason=length + 空正文，光看状态码判成功会把这看成成功
            row.setStatus(STATUS_UPSTREAM_ERROR);
            row.setErrorType("EmptyReply");
            row.setErrorMsg("模型没有返回正文（finish_reason=" + outcome.finishReason() + "）");
        }
    }

    private void applyFailure(ModelCallLog row, Throwable error, LocalDateTime startTime) {
        Throwable root = rootCause(error);
        row.setLatencyMs(elapsedMs(startTime));
        row.setStatus(isTimeout(root) ? STATUS_TIMEOUT : STATUS_UPSTREAM_ERROR);
        row.setErrorType(root.getClass().getSimpleName());
        row.setErrorMsg(StrUtil.maxLength(StrUtil.nullToEmpty(root.getMessage()), 480));
        if (root instanceof ModelHttpException http) {
            row.setHttpStatus(http.getStatusCode());
        }
    }

    /**
     * 请求正文的字符数，用来和实测 token 对比例。思考内容不计入（它不是我们要发出去的字）。
     */
    private int charsOf(List<Msg> messages) {
        if (messages == null) {
            return 0;
        }
        int total = 0;
        for (Msg message : messages) {
            List<ContentBlock> blocks = message.getContent();
            if (blocks == null) {
                continue;
            }
            for (ContentBlock block : blocks) {
                if (block instanceof TextBlock text && text.getText() != null) {
                    total += text.getText().length();
                }
            }
        }
        return total;
    }

    private boolean isTimeout(Throwable error) {
        return error instanceof java.util.concurrent.TimeoutException
            || error instanceof java.net.SocketTimeoutException
            || error.getClass().getSimpleName().toLowerCase().contains("timeout");
    }

    private Throwable rootCause(Throwable error) {
        Throwable current = error;
        List<Throwable> seen = new ArrayList<>();
        while (current.getCause() != null && current.getCause() != current && seen.add(current)) {
            current = current.getCause();
        }
        return current;
    }

    private long elapsedMs(LocalDateTime startTime) {
        return Duration.between(startTime, LocalDateTime.now()).toMillis();
    }
}
