package com.virtheart.palink.core.realtime;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;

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
 * 发布侧的六条行为：同人多端都收到、跨用户隔离、死连接（IOException / 已关）摘除后不再占位、
 * 对无连接用户静默、注销单端不连坐。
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
