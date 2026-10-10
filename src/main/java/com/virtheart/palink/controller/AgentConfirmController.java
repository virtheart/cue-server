package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.dto.ConfirmDecisionDTO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户对一张授权卡表态。
 *
 * <p>它不是"发一条消息"：语义是决策，所以走独立端点，不塞进
 * {@code POST /conversation/{id}/messages} 那条路里。那条做两件不对的事——它是<b>追加</b>一条
 * 新消息（而卡片要的是按 messageId 就地改那一条，见 {@code MessageWriter#updateAndPublish}），
 * 而它的 {@code type} 被 {@code MessageSendDTO} 的 {@code @Pattern} 限死在
 * TEXT/IMAGE/FILE/ORDER，AUTHORIZATION 根本进不去；决策更没有"内容"可当正文发。
 *
 * <p>归属不在这个类里判：userId 只从会话取、一路传进 {@link ConfirmService#decide}，那边比两次——
 * 查询自己带上 {@code user_id} 条件（真库那道边界），回出来的那一行再在 Java 里比一次。
 * 和 {@code AgentController} 同一个口径，少传一个参数就是越权。
 */
@RestController
@SaCheckLogin
@RequestMapping("/agent")
@RequiredArgsConstructor
@Tag(name = "智能体授权", description = "未决授权请求的决策")
public class AgentConfirmController {

    private final ConfirmService confirmService;

    /**
     * @param dto 决策（toolCallId + confirmed）
     * @return 空体；重复提交同样返回成功（幂等，不重复执行）
     */
    @PostMapping("/confirm")
    @Operation(summary = "同意或拒绝一次授权请求",
        description = "按 toolCallId 定位，只处理属于当前登录用户的记录；重复提交不重复执行")
    public Result<Void> confirm(@Valid @RequestBody ConfirmDecisionDTO dto) {
        // 这里的拆箱不会是 NPE：confirmed 带 @NotNull，"没带这个字段"已经退在 400 了（见 DTO 的字段注释）
        confirmService.decide(StpUtil.getLoginIdAsLong(), dto.getToolCallId(), dto.getConfirmed());
        return Result.ok();
    }
}
