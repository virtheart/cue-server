package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaIgnore;
import cn.dev33.satoken.stp.StpUtil;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.dto.LoginDTO;
import com.virtheart.palink.entity.vo.LoginVO;
import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.entity.vo.UserBriefVO;
import com.virtheart.palink.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证入口。
 *
 * <p>register 与 login 用 {@code @SaIgnore} 声明为匿名接口，logout 要求已登录。
 */
@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
@Tag(name = "认证", description = "注册、登录、注销")
public class AuthController {

    private final UserService userService;

    /**
     * 注册新用户。
     *
     * @return 新用户的基本信息；密码在此之后只以 BCrypt 散列存在库里
     */
    @PostMapping("/register")
    @SaIgnore
    @Operation(summary = "注册新用户", description = "密码以 BCrypt 散列落库；登录名/邮箱/手机号唯一")
    public Result<UserBriefVO> register(@Valid @RequestBody RegisterDTO dto) {
        return Result.ok(UserBriefVO.of(userService.register(dto)));
    }

    /**
     * 登录并建立 Sa-Token 会话，返回 token。
     *
     * <p>后续请求把该 token 原样放进 {@code sa-token.token-name} 配置指定的那个请求头，
     * 没有 Bearer 前缀。
     */
    @PostMapping("/login")
    @SaIgnore
    @Operation(summary = "登录并获取 token", description = "返回的 token 原样放进请求头（头名见 sa-token.token-name），无 Bearer 前缀")
    public Result<LoginVO> login(@Valid @RequestBody LoginDTO dto) {
        return Result.ok(userService.login(dto));
    }

    /**
     * 注销当前会话。application.yaml 里 is-concurrent=false，所以同一账号再次登录也会把旧 token 顶掉。
     */
    @PostMapping("/logout")
    @SaCheckLogin
    @Operation(summary = "注销当前会话")
    public Result<Void> logout() {
        StpUtil.logout();
        return Result.ok();
    }
}
