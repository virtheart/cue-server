package com.virtheart.palink.core.security;

import cn.dev33.satoken.stp.StpInterface;
import com.virtheart.palink.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Sa-Token 的角色与权限数据来源，{@code @SaCheckRole} 每次校验都会走这里。
 *
 * <p>登录主体就是 {@code UserService#login} 里传给 {@code StpUtil.login} 的用户 id，
 * 所以 loginId 直接当 cue_user.id 用，不再引入第二套主体标识。
 */
@Component
@RequiredArgsConstructor
public class StpInterfaceImpl implements StpInterface {

    private final UserService userService;

    private final RoleCache roleCache;

    /**
     * MVP 只做角色控制，没有权限（菜单/按钮）表，返回空列表而不是 null——
     * Sa-Token 会对返回值做遍历，null 会直接抛空指针。
     */
    @Override
    public List<String> getPermissionList(Object loginId, String loginType) {
        return List.of();
    }

    /**
     * 返回该用户启用中的角色码，结果按 {@link RoleCache} 缓存（Redis 里的 Account-Session，TTL 5 分钟，
     * 授权关系变化时显式失效）。
     *
     * <p>未命中时才回源，是一条 cue_role 内连 cue_user_role 的查询。
     */
    @Override
    public List<String> getRoleList(Object loginId, String loginType) {
        return roleCache.getOrLoad(loginId,
                () -> userService.listEnabledRoleCodes(Long.valueOf(loginId.toString())));
    }
}
