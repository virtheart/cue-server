package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.virtheart.palink.entity.ModelConfig;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.ToolSchema;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 按 cue_model_config 的 status、priority、并发上限挑型号并依次降级的一次性 Model。
 *
 * <p>调度规则：候选按 priority 升序排好，逐个试着占用并发位——占不到就往下走，占到了才发请求。
 * 所以"选一个空闲模型"这件事里没有轮询也没有定时任务，它发生在每次调用的入口。
 *
 * <p>只在首个响应块到达之前降级。已经开始吐字之后再出错就不换了：那样会把两个型号的输出
 * 拼成一段回答给用户，比直接报错更糟。
 *
 * <p>实例按调用创建、不跨调用共享，因此候选快照与 attempt 计数不需要并发防护。
 */
@Slf4j
public class ModelRouter implements Model {

    /** 判定为上游额度耗尽的关键字，命中即置 QUOTA_EXHAUSTED。 */
    private static final List<String> QUOTA_HINTS = List.of("quota", "arrear", "insufficient_balance", "额度", "欠费");

    private final ModelCatalog catalog;

    private final ModelFactory factory;

    private final CallLogWriter writer;

    private final CallContext ctx;

    private final List<ModelCatalog.Callable> candidates;

    private final AtomicReference<String> activeModelName = new AtomicReference<>("palink-router");

    private final AtomicReference<ModelConfig> activeRow = new AtomicReference<>();

    private final AtomicInteger attempts = new AtomicInteger();

    private final AtomicReference<Throwable> lastError = new AtomicReference<>();

    public ModelRouter(ModelCatalog catalog, ModelFactory factory, CallLogWriter writer, CallContext ctx) {
        this.catalog = catalog;
        this.factory = factory;
        this.writer = writer;
        this.ctx = ctx;
        this.candidates = catalog.candidates();
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        if (candidates.isEmpty()) {
            return Flux.error(new IllegalStateException("cue_model_config 没有可调度型号：全部禁用、仍在冷却，或密钥已停用"));
        }
        return attempt(0, messages, tools, options);
    }

    @Override
    public String getModelName() {
        return activeModelName.get();
    }

    /**
     * 最后一次真正发出去的配置行，用于回显"这次回答是谁给的"。
     */
    public ModelConfig activeRow() {
        return activeRow.get();
    }

    /**
     * 本次一共试了几个候选。
     */
    public int attemptsUsed() {
        return attempts.get();
    }

    private Flux<ChatResponse> attempt(int index, List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        if (index >= candidates.size()) {
            Throwable error = lastError.get();
            return Flux.error(error != null ? error
                : new IllegalStateException("候选型号全部不可用，共 " + candidates.size() + " 个"));
        }
        ModelCatalog.Callable callable = candidates.get(index);
        ModelConfig row = callable.config();
        ModelCatalog.Slot slot = catalog.occupy(row);
        if (slot == null) {
            // 并发位满不是失败，但必须留痕，否则"为什么没选 1 号"事后无从查起
            writer.writeRejected(callable, ctx, index + 1,
                "并发位已满：max_concurrency=" + row.getMaxConcurrency());
            return attempt(index + 1, messages, tools, options);
        }
        attempts.incrementAndGet();
        return Flux.defer(() -> {
            LocalDateTime startTime = LocalDateTime.now();
            List<ChatResponse> seen = Collections.synchronizedList(new ArrayList<>());
            AtomicReference<Long> firstTokenMs = new AtomicReference<>();
            String snapshot = optionsSnapshot(row);
            Model model;
            try {
                model = factory.create(callable);
            }
            catch (RuntimeException ex) {
                writer.write(callable, ctx, new CallLogWriter.Attempt(index + 1, startTime, seen, ex, null), messages,
                    snapshot);
                catalog.release(slot);
                lastError.compareAndSet(null, ex);
                return attempt(index + 1, messages, tools, options);
            }
            activeRow.set(row);
            activeModelName.set(row.getModelCode());
            return model.stream(messages, tools, effectiveOptions(row, options))
                .switchOnFirst((signal, flux) -> {
                    if (signal.isOnError()) {
                        Throwable error = signal.getThrowable();
                        writer.write(callable, ctx,
                            new CallLogWriter.Attempt(index + 1, startTime, seen, error, firstTokenMs.get()), messages,
                            snapshot);
                        catalog.release(slot);
                        lastError.compareAndSet(null, error);
                        if (isAuthFailure(error)) {
                            // 401/403 是这把密钥本身的问题：换同密钥的下一个型号没有意义，整条链到此为止
                            return Flux.error(error);
                        }
                        if (isQuotaExhausted(error)) {
                            catalog.markQuotaExhausted(row, LocalDateTime.now().plusSeconds(catalog.cooldownSeconds()));
                        }
                        else {
                            catalog.recordFailure(row);
                        }
                        return attempt(index + 1, messages, tools, options);
                    }
                    return flux.doOnNext(response -> {
                            firstTokenMs.compareAndSet(null, elapsedMs(startTime));
                            seen.add(response);
                        })
                        .doOnComplete(() -> {
                            writer.write(callable, ctx,
                                new CallLogWriter.Attempt(index + 1, startTime, seen, null, firstTokenMs.get()),
                                messages, snapshot);
                            catalog.recordSuccess(row.getId());
                        })
                        .doOnError(error -> {
                            writer.write(callable, ctx,
                                new CallLogWriter.Attempt(index + 1, startTime, seen, error, firstTokenMs.get()),
                                messages, snapshot);
                            catalog.recordFailure(row);
                            lastError.compareAndSet(null, error);
                        })
                        .doFinally(signalType -> catalog.release(slot));
                });
        });
    }

    /**
     * 调用方显式给的值优先，行上的 gen_options 只兜底。
     *
     * <p>思考模式必须走 additionalBodyParam：OpenAI 兼容扩展不读 ModelCreationContext 上的思考开关，
     * 而本期策略是一律开启。
     */
    private GenerateOptions effectiveOptions(ModelConfig row, GenerateOptions options) {
        GenerateOptions defaults = rowDefaults(row);
        if (defaults == null) {
            return options;
        }
        if (options == null) {
            return defaults;
        }
        return GenerateOptions.mergeOptions(options, defaults);
    }

    private GenerateOptions rowDefaults(ModelConfig row) {
        GenerateOptions.Builder builder = GenerateOptions.builder();
        boolean filled = false;
        if (StrUtil.isNotBlank(row.getGenOptions()) && JSONUtil.isTypeJSON(row.getGenOptions())) {
            JSONObject json = JSONUtil.parseObj(row.getGenOptions());
            if (json.containsKey("temperature")) {
                builder.temperature(json.getDouble("temperature"));
                filled = true;
            }
            if (json.containsKey("topP")) {
                builder.topP(json.getDouble("topP"));
                filled = true;
            }
            if (json.containsKey("maxTokens")) {
                builder.maxTokens(json.getInt("maxTokens"));
                filled = true;
            }
            if (json.containsKey("seed")) {
                builder.seed(json.getLong("seed"));
                filled = true;
            }
        }
        if (row.getMaxOutputTokens() != null) {
            builder.maxTokens(row.getMaxOutputTokens());
            filled = true;
        }
        if (row.getEnableThinking() != null) {
            builder.additionalBodyParam("enable_thinking", row.getEnableThinking() == 1);
            filled = true;
        }
        return filled ? builder.build() : null;
    }

    /**
     * 实发参数快照，供事后复核"那次到底带没带思考开关"。不含密钥。
     */
    private String optionsSnapshot(ModelConfig row) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("modelCode", row.getModelCode());
        snapshot.put("apiStyle", row.getApiStyle());
        snapshot.put("baseUrl", row.getBaseUrl());
        snapshot.put("stream", row.getStream());
        snapshot.put("enableThinking", row.getEnableThinking());
        snapshot.put("genOptions", StrUtil.isBlank(row.getGenOptions()) ? null : JSONUtil.parseObj(row.getGenOptions()));
        return JSONUtil.toJsonStr(snapshot);
    }

    private boolean isAuthFailure(Throwable error) {
        Integer status = httpStatusOf(error);
        return status != null && (status == 401 || status == 403);
    }

    /**
     * 额度耗尽的判定是启发式的：HTTP 402，或错误文案里出现额度/欠费类关键字。
     *
     * <p>开发期全型号共用一把 key、账号有额度，所以这条路径本轮不会被真实触发；
     * 等真见到百炼的额度报错，应当按它的 code 字段收紧而不是留着这串关键字。
     */
    private boolean isQuotaExhausted(Throwable error) {
        Integer status = httpStatusOf(error);
        if (status != null && status == 402) {
            return true;
        }
        String message = StrUtil.nullToEmpty(rootCause(error).getMessage()).toLowerCase(Locale.ROOT);
        return QUOTA_HINTS.stream().anyMatch(message::contains);
    }

    private Integer httpStatusOf(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ModelHttpException http) {
                return http.getStatusCode();
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return null;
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
        return java.time.Duration.between(startTime, LocalDateTime.now()).toMillis();
    }
}
