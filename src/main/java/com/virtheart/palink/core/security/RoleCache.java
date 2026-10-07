package com.virtheart.palink.core.security;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

/**
 * 角色码缓存，挂在 Sa-Token 的 Account-Session 上。
 *
 * <p>为什么这么做：Sa-Token 对 {@code StpInterface} 的返回值<b>默认不做任何缓存</b>（官方 Javadoc 明确
 * 要求使用方自己实现读写缓存），不缓存就是每次鉴权两趟 MySQL。
 * SaSession 由 {@code SaTokenDao}（本项目是 sa-token-redis-template）持久化到 Redis，
 * 写入时 {@code set()} 内部会调 {@code update()} 落盘，因此多实例共享同一份缓存，
 * 在一台机器上失效对其他实例同样立即生效。
 *
 * <p>读取必须走 {@code getList(key, String.class, loader)}：session 从 Redis 反序列化回来后集合元素类型不固定，
 * 这个 API 内部会做元素类型转换；直接 {@code get} 拿到的是原始对象，不能当 List&lt;String&gt; 用。
 */
@Component
public class RoleCache {

    /** 缓存的角色码集合 */
    private static final String KEY_CODES = "palink:role-codes";

    /** 集合的过期时间戳，用字符串存，避开 JSON 反序列化把数字读成 Integer 还是 Long 的歧义 */
    private static final String KEY_EXPIRE_AT = "palink:role-codes-expire-at";

    /**
     * 新鲜期，默认 5 分钟。SaSession 没有按 key 过期，整个会话默认 30 天，
     * 光靠授权时的显式失效挡不住"直接改库"这类绕过应用的变更，所以再加一层到期重查。
     *
     * <p>可在 application.yaml 用 {@code palink.security.role-cache-ttl} 覆盖（支持 5m、3s 这类写法）。
     */
    private final Duration ttl;

    public RoleCache(@Value("${palink.security.role-cache-ttl:5m}") Duration ttl) {
        this.ttl = ttl;
    }

    /**
     * 命中且未过期直接返回缓存，否则回源并写回缓存。
     *
     * @param loginId Sa-Token 的登录主体 id，即 cue_user.id
     * @param loader  回源查询，仅在缓存缺失或过期时执行
     */
    public List<String> getOrLoad(Object loginId, Supplier<List<String>> loader) {
        SaSession session = StpUtil.getSessionByLoginId(loginId, false);
        if (session == null) {
            return loader.get();
        }
        if (!isFresh(session)) {
            evict(session);
        }
        return session.getList(KEY_CODES, String.class, () -> {
            List<String> codes = loader.get();
            session.set(KEY_EXPIRE_AT, String.valueOf(System.currentTimeMillis() + ttl.toMillis()));
            return codes;
        });
    }

    /**
     * 清除某个用户的角色缓存，授权关系变化后必须调用，否则要等到 TTL 才生效。
     */
    public void evict(Long userId) {
        SaSession session = StpUtil.getSessionByLoginId(userId, false);
        if (session != null) {
            evict(session);
        }
    }

    private boolean isFresh(SaSession session) {
        Object expireAt = session.get(KEY_EXPIRE_AT);
        if (expireAt == null) {
            return false;
        }
        return Long.parseLong(String.valueOf(expireAt)) > System.currentTimeMillis();
    }

    private void evict(SaSession session) {
        session.delete(KEY_CODES);
        session.delete(KEY_EXPIRE_AT);
    }
}
