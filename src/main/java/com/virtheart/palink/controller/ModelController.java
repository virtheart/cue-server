package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.model.CallContext;
import com.virtheart.palink.core.model.CallLogWriter;
import com.virtheart.palink.core.model.ModelCatalog;
import com.virtheart.palink.core.model.ModelFactory;
import com.virtheart.palink.core.model.ModelRouter;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.ModelConfig;
import com.virtheart.palink.entity.dto.ModelProbeDTO;
import com.virtheart.palink.entity.vo.ModelProbeVO;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ChatResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;

/**
 * 模型目录的探测入口：把一次真实请求打出去，用来验证配置是否可用。
 *
 * <p>它走的是和将来 Agent 对话完全相同的调度链（候选集 → 并发位 → 降级 → 落日志），
 * 所以"配好了能不能用"这件事在这里就能得到答案，不必等 Agent 运行时。
 *
 * <p>没有列型号、改状态的接口：目录现在是运维直接写库维护的，等管理端界面定下来再补，
 * 先开接口只会多一套要维护的入参校验。
 */
@Slf4j
@RestController
@SaCheckLogin
@RequestMapping("/model")
@RequiredArgsConstructor
@Tag(name = "模型", description = "模型调度链的连通性探测")
public class ModelController {

    /** 场景标记，落进 cue_model_call_log.scene，与真实对话区分开。 */
    private static final String SCENE_PROBE = "PROBE";

    /**
     * 探测的整体等待上限。思考型模型首字可能等十几秒，2 秒一次的默认超时会把一次正常调用判成失败；
     * 但它也不能无限等——那会一直占着一个 web 线程和一个并发位。
     */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(120);

    private final ModelCatalog modelCatalog;

    private final ModelFactory modelFactory;

    private final CallLogWriter callLogWriter;

    /**
     * 发一句话出去，看调度链能不能拿到回答。
     *
     * @param dto 要发送的内容
     * @return 回答正文、实际型号、尝试次数与 token 计数
     */
    @PostMapping("/probe")
    @Operation(summary = "探测一次模型调用", description = "走完整调度链，每次尝试都落一行 cue_model_call_log")
    public Result<ModelProbeVO> probe(@Valid @RequestBody ModelProbeDTO dto) {
        Long userId = StpUtil.getLoginIdAsLong();
        ModelRouter router = new ModelRouter(modelCatalog, modelFactory, callLogWriter,
            new CallContext(userId, null, null, null, SCENE_PROBE));
        Msg message = Msg.builder().role(MsgRole.USER).textContent(dto.getPrompt()).build();
        List<ChatResponse> responses;
        long startedAt = System.nanoTime();
        try {
            responses = router.stream(List.of(message), List.of(), null).collectList().block(PROBE_TIMEOUT);
        }
        catch (RuntimeException ex) {
            throw new BizException(HttpStatus.BAD_GATEWAY.value(), "模型调用失败：" + describe(ex));
        }
        CallLogWriter.Outcome outcome = CallLogWriter.observe(responses);
        ModelConfig row = router.activeRow();
        ModelProbeVO vo = new ModelProbeVO();
        vo.setAttemptsUsed(router.attemptsUsed());
        if (row != null) {
            vo.setProvider(row.getProvider());
            vo.setModelCode(row.getModelCode());
        }
        if (outcome != null) {
            vo.setReply(outcome.reply());
            vo.setFinishReason(outcome.finishReason());
            if (outcome.usage() != null) {
                vo.setInputTokens(outcome.usage().getInputTokens());
                vo.setOutputTokens(outcome.usage().getOutputTokens());
                vo.setCachedTokens(outcome.usage().getCachedTokens());
                vo.setTotalTokens(outcome.usage().getTotalTokens());
            }
        }
        vo.setLatencyMs(Duration.ofNanos(System.nanoTime() - startedAt).toMillis());
        return Result.ok(vo);
    }

    /**
     * 给前端的失败摘要只取最内层原因，不带堆栈也不带密钥。
     */
    private String describe(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
