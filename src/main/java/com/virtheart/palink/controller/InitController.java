package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaIgnore;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.vo.InitStatusVO;
import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.entity.vo.UserBriefVO;
import com.virtheart.palink.service.InitService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 系统初始化入口：补齐内置角色并创建第一个管理员账号。
 *
 * <p>{@code @SaIgnore} 让整个控制器匿名可达——系统还没有任何账号，不可能要求登录。
 * 安全性靠"自己关自己"：admin 角色一旦授予过任何人，后续调用一律 409。
 */
@RestController
@SaIgnore
@RequestMapping("/init")
@RequiredArgsConstructor
@Tag(name = "系统初始化", description = "首个管理员账号；无需登录，只能成功一次")
public class InitController {

    private final InitService initService;

    /**
     * 查询系统是否已初始化。
     *
     * <p>公开可查，因为登录页要先知道该展示"设置管理员"还是"登录"；它只吐一个布尔值，
     * 不含任何账号信息。
     */
    @GetMapping("/status")
    @Operation(summary = "查询是否已初始化", description = "前端据此决定展示初始化引导页还是登录页")
    public Result<InitStatusVO> status() {
        return Result.ok(new InitStatusVO(initService.isInitialized()));
    }

    /**
     * 初始化管理员。
     *
     * @param dto 用户名、密码（8-32 位）等注册资料，密码只以 BCrypt 散列落库
     * @return 新管理员的基本信息，可直接用于下一步登录
     */
    @PostMapping
    @Operation(summary = "初始化管理员账号", description = "补齐内置角色、创建账号并绑定 admin；已初始化过则返回 409")
    public Result<UserBriefVO> init(@Valid @RequestBody RegisterDTO dto) {
        return Result.ok(UserBriefVO.of(initService.initAdmin(dto)));
    }
}
