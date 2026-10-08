package com.virtheart.palink.core.realtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * 会话生命周期与心跳。业务事件一律由 {@link RealtimePublisher} 推，本类只做三件事：
 * 上线下线登记、ping→pong、关连接时注销；类里唯一记日志的失败面是回 pong 失败（warn 后不上抛——
 * 往死连接发消息失败不该有任何上抛的异常），关连接路径没有别的兜底。
 *
 * <p>ping 的判定不解析 JSON：负载里包含引号包起来的 {@code "ping"} 记号即回 pong——
 * 不是按信封 {@code type} 判、也不是整串相等；{@code {"v":1,"type":"ping"}} 只是"包含"该记号。
 */
@Slf4j
@Component
public class RealtimeWebSocketHandler extends TextWebSocketHandler {

    private final WebSocketEventHub hub;

    public RealtimeWebSocketHandler(WebSocketEventHub hub) {
        this.hub = hub;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Long userId = (Long) session.getAttributes().get(RealtimeHandshakeInterceptor.USER_ID_ATTRIBUTE);
        hub.register(userId, session);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        if (message.getPayload() != null && message.getPayload().contains("\"ping\"")) {
            try {
                session.sendMessage(new TextMessage(RealtimeEvent.pongJson()));
            }
            catch (Exception ex) {
                log.warn("回 pong 失败 session={}", session.getId(), ex);
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        Long userId = (Long) session.getAttributes().get(RealtimeHandshakeInterceptor.USER_ID_ATTRIBUTE);
        hub.unregister(userId, session);
        super.afterConnectionClosed(session, status);
    }
}
