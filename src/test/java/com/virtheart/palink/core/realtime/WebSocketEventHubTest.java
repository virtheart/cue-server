package com.virtheart.palink.core.realtime;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发布侧的八条行为：同人多端都收到、跨用户隔离、死连接（IOException / 已关）摘除后不再占位、
 * 对无连接用户静默、注销单端不连坐、序列化失败只记日志不外抛、事件为 null 静默返回。
 *
 * <p>用 Mockito 会话替身而不是真容器：真链路由 Task 4 的门控真跑覆盖（RANDOM_PORT）；
 * 这里钉的是"同一份 payload 广播给集合里每一条"与"任何发送失败只摘连接、不外抛"——
 * publish 落在消息落库路径上（T3 的 append 调用点），抛一次就污染一次落库。
 *
 * <p>会话替身一律 {@code isOpen=true} 起步；关连接场景单测里显式拧成 false。
 */
class WebSocketEventHubTest {

    private static final long USER = 7L;
    private static final RealtimeEvent EVENT =
        RealtimeEvent.messageCreated("66f0", 42L, 7L, "AGENT", "TEXT", "这条消息的摘要", 1759999999999L);

    private final WebSocketEventHub hub = new WebSocketEventHub();

    /**
     * register 的 INFO 与死连接摘除的带栈 WARN 都按设计会打：收进内存，裸跑输出保持干净
     * （9 处既有先例的同一做法），死连接那条顺带钉成断言。
     */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);     // 只收进内存里的列表，不把带栈的 warn 刷进裸跑输出
    }

    @AfterEach
    void tearDown() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(WebSocketEventHub.class);
    }

    @Test
    void 同一用户两条连接都收到() throws Exception {
        WebSocketSession phone = openSession("phone");
        WebSocketSession pad = openSession("pad");
        hub.register(USER, phone);
        hub.register(USER, pad);

        hub.publish(USER, EVENT);

        ArgumentCaptor<TextMessage> phoneMsg = ArgumentCaptor.forClass(TextMessage.class);
        ArgumentCaptor<TextMessage> padMsg = ArgumentCaptor.forClass(TextMessage.class);
        verify(phone).sendMessage(phoneMsg.capture());
        verify(pad).sendMessage(padMsg.capture());
        assertThat(phoneMsg.getValue().getPayload())
            .as("两端收到同一份序列化结果（publish 序列化一次再广播）")
            .isEqualTo(EVENT.json());
        assertThat(padMsg.getValue().getPayload()).isEqualTo(phoneMsg.getValue().getPayload());
    }

    @Test
    void 跨用户隔离另一用户一条都不发() throws Exception {
        WebSocketSession mine = openSession("mine");
        WebSocketSession other = openSession("other");
        hub.register(USER, mine);
        hub.register(USER + 1, other);

        hub.publish(USER, EVENT);

        verify(mine).sendMessage(any(TextMessage.class));
        verify(other, never())
            .sendMessage(any(TextMessage.class));
    }

    @Test
    void 一条连接发送抛IOException另一条仍收到且死连接被摘除() throws Exception {
        WebSocketSession dead = openSession("dead");
        WebSocketSession alive = openSession("alive");
        hub.register(USER, dead);
        hub.register(USER, alive);
        doThrow(new IOException("连接已断")).when(dead).sendMessage(any(TextMessage.class));

        assertThatCode(() -> hub.publish(USER, EVENT))
            .as("落库路径上不允许推送异常上抛")
            .doesNotThrowAnyException();

        ArgumentCaptor<TextMessage> aliveMsg = ArgumentCaptor.forClass(TextMessage.class);
        verify(alive).sendMessage(aliveMsg.capture());
        assertThat(aliveMsg.getValue().getPayload()).isEqualTo(EVENT.json());
        assertThat(hub.isOnline(USER)).as("alive 还在，用户仍在线").isTrue();

        hub.publish(USER, EVENT);

        verify(dead, times(1))
            .sendMessage(any(TextMessage.class));
        verify(alive, times(2)).sendMessage(any(TextMessage.class));

        assertThat(logs.list)
            .filteredOn(event -> event.getLevel() == Level.WARN)
            .as("摘除死连接必须留下恰好一条 WARN（带原始 IOException）：摘除动作静默，日志是唯一痕迹")
            .singleElement()
            .satisfies(event -> {
                assertThat(event.getFormattedMessage()).contains("推送失败，摘除死连接", "session=dead");
                assertThat(event.getThrowableProxy()).isInstanceOf(ThrowableProxy.class);
            });
    }

    @Test
    void 已关连接收到即摘除且不外抛() throws Exception {
        WebSocketSession closed = openSession("closed");
        when(closed.isOpen()).thenReturn(false);
        hub.register(USER, closed);

        assertThatCode(() -> hub.publish(USER, EVENT)).doesNotThrowAnyException();

        verify(closed, never()).sendMessage(any(TextMessage.class));
        assertThat(hub.isOnline(USER))
            .as("已关连接不能留下来撑'在线'门面（否则⑤的在线抑制会永远压住离线推送）")
            .isFalse();

        hub.publish(USER, EVENT);
        verify(closed, never()).sendMessage(any(TextMessage.class));
    }

    @Test
    void publish到没有连接的用户静默返回() {
        assertThatCode(() -> hub.publish(USER, EVENT))
            .as("没连接不是错误路径，静默返回（不抛、不 NPE）")
            .doesNotThrowAnyException();

        assertThat(hub.isOnline(USER)).isFalse();
    }

    @Test
    void 序列化失败只记一条ERROR不外抛也不发送() throws Exception {
        WebSocketSession session = openSession("s1");
        hub.register(USER, session);

        // 非有限 Double 会让 hutool 在 json() 里确定性抛 JSONException（内部再包成 IllegalStateException）——
        // 这是"publish 永不外抛"里此前没有测试咬住的唯一分支
        assertThatCode(() -> hub.publish(USER, new RealtimeEvent("x", Map.of("bad", Double.NaN))))
            .as("序列化失败是自伤场景：抛在这里会污染调用方（MessageWriter 落库路径）")
            .doesNotThrowAnyException();

        verify(session, never()).sendMessage(any(TextMessage.class));
        assertThat(logs.list)
            .filteredOn(event -> event.getLevel() == Level.ERROR)
            .as("丢掉这一次推送必须留恰好一条 ERROR（带原始异常），不能静默吞掉")
            .singleElement()
            .satisfies(event -> {
                assertThat(event.getFormattedMessage()).contains("事件序列化失败", "type=x");
                assertThat(event.getThrowableProxy()).isInstanceOf(ThrowableProxy.class);
            });
    }

    @Test
    void publish事件为null不抛也不发送() throws Exception {
        WebSocketSession session = openSession("s1");
        hub.register(USER, session);

        // 先登记一条连接，publish 才会走到序列化分支——空集合会短路，咬不住这条回归
        assertThatCode(() -> hub.publish(USER, null))
            .as("null 事件是调用方误用：publish 的 never-throws 契约不因误用而破")
            .doesNotThrowAnyException();

        verify(session, never()).sendMessage(any(TextMessage.class));
        assertThat(hub.isOnline(USER)).as("误用不该连坐已登记的连接").isTrue();
    }

    @Test
    void unregister只摘自己那一条另一条仍在() throws Exception {
        WebSocketSession phone = openSession("phone");
        WebSocketSession pad = openSession("pad");
        hub.register(USER, phone);
        hub.register(USER, pad);

        hub.unregister(USER, phone);

        assertThat(hub.isOnline(USER))
            .as("注销一条不能把同一用户的其他端连坐（T1 复核的行为钉）")
            .isTrue();
        hub.publish(USER, EVENT);
        verify(pad).sendMessage(any(TextMessage.class));
        verify(phone, never()).sendMessage(any(TextMessage.class));
    }

    private static WebSocketSession openSession(String id) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        return session;
    }
}
