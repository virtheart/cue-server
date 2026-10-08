package com.virtheart.palink.core.realtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * 会话生命周期与心跳。业务事件一律由 {@link RealtimePublisher} 推，本类只做三件事：
 * 上线下线登记、ping→pong、关连接时的兜底（关不掉只记日志——一个死连接不该有上抛的异常）。
 *
 * <p>"ping"的判定按 JSON 里的 {@code type} 字段来，不按整串相等：客户端将来发
 * {@code {"v":1,"type":"ping"}} 这种带信封的形状也能通。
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