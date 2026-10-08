package com.virtheart.palink.core.realtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版连接登记表：{@code userId → 多条连接}（同一个人多端都要收）。
 *
 * <p>register/unregister 由 {@link RealtimeWebSocketHandler} 在连接建立/关闭时调用；
 * 发布口（{@code implements RealtimePublisher} 与 publish/isOnline）是 Task 2 的事，
 * 本类现在只承担登记职责。
 *
 * <p>容器用 {@code ConcurrentHashMap} + {@code newKeySet()}：注册/注销发生在 WS 线程，
 * 读取发生在业务线程序（Task 2 的发送），且发送要在迭代中摘除死连接——迭代必须允许并发修改。
 *
 * <p>userId 为 null 一律静默忽略：握手通过后 attributes 里必有 userId，正常不会发生；
 * 忽略比抛 NPE 稳——登记失败不该把一个连接线程打挂。
 */
@Slf4j
@Component
public class WebSocketEventHub {

    private final Map<Long, Set<WebSocketSession>> sessions = new ConcurrentHashMap<>();

    /** 登记一条连接（由 handler 在握手成功后调用）。 */
    void register(Long userId, WebSocketSession session) {
        if (userId == null) {
            return;
        }
        sessions.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(session);
        log.info("实时连接建立 user={} session={} 现共 {} 条", userId, session.getId(), sessions.get(userId).size());
    }

    /** 摘掉一条连接（断开时调用；重复调用无害）。 */
    void unregister(Long userId, WebSocketSession session) {
        if (userId == null) {
            return;
        }
        Set<WebSocketSession> set = sessions.get(userId);
        if (set != null) {
            set.remove(session);
            if (set.isEmpty()) {
                sessions.remove(userId, set);
            }
        }
    }
}