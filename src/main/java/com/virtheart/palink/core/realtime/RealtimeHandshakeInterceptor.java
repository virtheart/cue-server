package com.virtheart.palink.core.realtime;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/**
 * 握手鉴权：token 头名与 REST 完全一致（{@code sa-token.token-name=Authorization}，无 Bearer 前缀）。
 *
 * <p>为什么不指望 Sa-Token 那条全局 MVC 拦截器：WS 的 handler mapping 是否被 MVC 拦截器覆盖
 * 不由我们控制；这里显式验一次 = fail closed，验不过直接 401，连接根本建立不起来。
 *
 * <p>{@code /ws} 在 {@code SaTokenConfig.excludePathPatterns} 里（那条排除清单按配置类自己的分工，
 * 只留给"加不了注解的路径"，WS 端点正属此列），所以这里必须是唯一且完整的鉴权点。
 */
@Component
public class RealtimeHandshakeInterceptor implements HandshakeInterceptor {

    /** 会话属性键：handler 从 attributes 拿 userId 注册进 Hub。 */
    static final String USER_ID_ATTRIBUTE = "userId";

    private final TokenResolver tokenResolver;

    public RealtimeHandshakeInterceptor(TokenResolver tokenResolver) {
        this.tokenResolver = tokenResolver;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        Long userId = tokenResolver.userIdOf(request.getHeaders().getFirst("Authorization"));
        if (userId == null) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            // RFC 9110：401 必须带至少一个 challenge（这里是 token 鉴权，用 Bearer）。
            // 缺它时 JSR-356 客户端的报错是半截抱怨（"Failed to handle HTTP response code [401].
            // Missing [WWW-Authenticate] header in response"）；带上它，拒绝才是客户端看得懂的错误。
            response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            return false;
        }
        attributes.put(USER_ID_ATTRIBUTE, userId);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler handler, Exception exception) {
    }
}
