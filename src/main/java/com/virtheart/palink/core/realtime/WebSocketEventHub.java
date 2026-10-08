package com.virtheart.palink.core.realtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版发布口：{@code userId → 多条连接}（同一个人多端都要收）。
 *
 * <p>发送要对**单个 session 加锁**：Spring 的 {@code WebSocketSession} 不允许并发 send
 * （并发写同一连接会撞 IllegalStateException）。锁粒度到 session，用户级广播不受影响。
 *
 * <p>任何发送失败（连接已关、底层 IO 断）都只做两件事：记一条日志、把这条死连接摘掉——
 * 绝不外抛。调用方（MessageWriter.append）在消息落库路径上，那里不该有推送带来的异常。
 *
 * <p>会话集合用 {@code ConcurrentHashMap.newKeySet()}：读写都在 WS 线程与业务线程两侧，
 * 迭代要允许并发修改（摘除发生在迭代中）。
 *
 * <p>userId 为 null 一律静默忽略：握手通过后 attributes 里必有 userId，正常不会发生；
 * 忽略比抛 NPE 稳——登记失败不该把一个连接线程打挂。
 */
@Slf4j
@Component
public class WebSocketEventHub implements RealtimePublisher {

    private final Map<Long, Set<WebSocketSession>> sessions = new ConcurrentHashMap<>();

    /** 登记一条连接（由 handler 在握手成功后调用）。 */
    void register(Long userId, WebSocketSession session) {
        if (userId == null) {
            return;
        }
        // add 必须放进 compute 的原子段：若照旧"computeIfAbsent 取出、在锁外 add"，与同键 unregister 的 computeIfPresent
        // 交错时——对方先摘空映射，这边的 add 落进已与映射脱钩的旧 set——新连接成孤儿，永远收不到事件（T1 复核实测的窗口，收进本段关掉）
        Set<WebSocketSession> set = sessions.compute(userId, (k, current) -> {
            if (current == null) {
                current = ConcurrentHashMap.newKeySet();
            }
            current.add(session);
            return current;
        });
        log.info("实时连接建立 user={} session={} 现共 {} 条", userId, session.getId(), set.size());
    }

    /** 摘掉一条连接（断开时调用；重复调用无害）。 */
    void unregister(Long userId, WebSocketSession session) {
        if (userId == null) {
            return;
        }
        // 必须 computeIfPresent：判空与摘映射要在同一把 per-key 锁内完成；check-then-remove 与 register 交错会把刚被重加成员的那张 set 整个摘掉，新连接成孤儿（收不到叫醒）
        sessions.computeIfPresent(userId, (k, set) -> {
            set.remove(session);
            return set.isEmpty() ? null : set;
        });
    }

    @Override
    public void publish(long userId, RealtimeEvent event) {
        if (event == null) {
            // 调用方误用：静默返回——放行的话 event.json() 的 NPE 会被 catch 住，日志行 event.type() 再解引用一次抛回调用方
            return;
        }
        Set<WebSocketSession> set = sessions.get(userId);
        if (set == null || set.isEmpty()) {
            return;
        }
        String payload;
        try {
            payload = event.json();
        }
        catch (RuntimeException ex) {
            log.error("事件序列化失败，丢掉这一次推送 user={} type={}", userId, event.type(), ex);
            return;
        }
        Iterator<WebSocketSession> it = set.iterator();
        while (it.hasNext()) {
            WebSocketSession session = it.next();
            try {
                synchronized (session) {
                    if (session.isOpen()) {
                        session.sendMessage(new TextMessage(payload));
                    }
                    else {
                        it.remove();
                    }
                }
            }
            catch (IOException | RuntimeException ex) {
                log.warn("推送失败，摘除死连接 user={} session={}", userId, session.getId(), ex);
                it.remove();
            }
        }
    }

    @Override
    public boolean isOnline(long userId) {
        Set<WebSocketSession> set = sessions.get(userId);
        return set != null && !set.isEmpty();
    }
}
