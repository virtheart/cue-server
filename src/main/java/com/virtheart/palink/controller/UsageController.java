package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.vo.UsageTokensVO;
import com.virtheart.palink.service.UsageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Token 用量聚合，喂移动端 Tokens 页。
 *
 * <p>userId 一律从会话里取，与 {@code /conversation} 同一套做法：身份一旦能从入参来，
 * 就成了"改个数字就能看别人烧了多少 token"。
 *
 * <p>没有时间序列端点：页面上只有总量与按 Agent 的拆分两块，本期没要求曲线，
 * 先不加一个没人消费的粒度参数。
 */
@RestController
@SaCheckLogin
@RequestMapping("/usage")
@RequiredArgsConstructor
@Tag(name = "用量", description = "当前登录用户的 token 用量统计")
public class UsageController {

    private final UsageService usageService;

    /**
     * 按范围聚合本人 token 用量：总量 + 按智能体拆分（total 降序）。
     *
     * <p>range 不给默认值：少传是客户端 bug，服务层按 400 拒（见 {@code UsageServiceImpl.fromOf}），
     * 静默兜成某个范围只会让端上的错误请求看起来"一直在正常工作"。
     */
    @GetMapping("/tokens")
    @Operation(summary = "Token 用量", description = "range=today|7d|all；只统计当前用户；按智能体拆分的 total 降序")
    public Result<UsageTokensVO> tokens(
        @Parameter(description = "统计范围：today 今天、7d 近 7 天（含今天）、all 全部") @RequestParam(required = false) String range) {
        return Result.ok(usageService.tokens(StpUtil.getLoginIdAsLong(), range));
    }
}
