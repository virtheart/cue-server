package com.virtheart.palink.core.realtime;

/**
 * token → userId 的唯一解析口。
 *
 * <p>为什么薄成一层：握手拦截器要能单测（"坏 token 就 401"这条规则），
 * 而 Sa-Token 的静态 {@code StpUtil} 在单测里没有上下文可用；把解析抽成接口，
 * 替身一塞就能跑真规则，真实现只做一件事——调 {@code StpUtil.getLoginIdByToken}。
 */
public interface TokenResolver {

    /**
     * @param token Authorization 头里那个值（无 Bearer 前缀），可为 null
     * @return 登录用户 id；token 缺失/无效/过期一律 null
     */
    Long userIdOf(String token);
}
