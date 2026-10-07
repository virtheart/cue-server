package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.dto.ProfileUpdateDTO;
import com.virtheart.palink.entity.vo.UserVO;
import com.virtheart.palink.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 个人自助资料：当前登录用户读自己的账号、换自己的头像，不需要 admin 角色。
 *
 * <p>与 {@link UserController} 分开建类，是因为那边整类标了 {@code @SaCheckRole(admin)}，
 * Sa-Token 的类级注解会作用于该类全部方法，把自助接口放进去就等于要求普通用户具备管理员角色。
 */
@RestController
@RequestMapping("/user/profile")
@RequiredArgsConstructor
@Tag(name = "个人自助", description = "当前登录用户读自己的资料、换自己的头像")
public class ProfileController {

    private final UserService userService;

    private final AvatarView avatarView;

    /**
     * 查询当前登录用户的资料。
     *
     * <p>用户身份取自 Sa-Token 会话，不接受任何入参——传 id 就等于允许查别人。
     * 响应给 {@link UserVO}：和 {@code GET /user/{id}} 是同一个形状的两个出口，
     * 少换一边就会出现两套用户结构；散列也因此根本不在字段表里。
     *
     * @return 当前登录用户；会话存在但行已被逻辑删除时返回 404
     */
    @GetMapping
    @SaCheckLogin
    @Operation(summary = "查询当前登录用户的资料", description = "身份取自会话，不接受入参")
    public Result<UserVO> profile() {
        return Result.ok(UserVO.of(userService.getRequired(StpUtil.getLoginIdAsLong()), avatarView));
    }

    /**
     * 换当前登录用户的头像。
     *
     * @param dto 头像对象 key；不是本桶 key 或不属于本人时 400
     * @return 与 {@code GET /user/profile} 同形的最新资料
     */
    @PutMapping
    @SaCheckLogin
    @Operation(summary = "更新当前登录用户的头像", description = "只接受本人上传得到的对象 key")
    public Result<UserVO> updateProfile(@Valid @RequestBody ProfileUpdateDTO dto) {
        Long userId = StpUtil.getLoginIdAsLong();
        return Result.ok(UserVO.of(userService.updateProfile(userId, dto), avatarView));
    }
}
