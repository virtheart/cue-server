package com.virtheart.palink.core.realtime;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 握手鉴权三条规则：没头拒、坏 token 拒、好 token 放行且 userId 进 attributes。
 *
 * <p>三条都得单独钉：{@code /ws} 已排除在 Sa-Token 的 MVC 拦截之外，这个拦截器是端点唯一鉴权点——
 * 拒的两条管"没登录的人连不上"；放行那条管"登录的人 handler 能从 attributes 里拿到 userId"
 * （拿不到会退化成 {@code register(null, session)} 静默不登记：连接还在、事件永远不来，错得很安静）。
 *
 * <p>token→userId 的替身与 SaTokenResolver 同语义（缺失/无效/过期一律 null）；
 * 真 Sa-Token 那半由 Task 4 的门控真跑验（单测里没有 Sa-Token 上下文）。
 */
class RealtimeHandshakeInterceptorTest {

    /** 与 SaTokenResolver 同语义的替身：好 token → 7L，其余（null / 坏串 / 过期串）→ null。 */
    private static final TokenResolver RESOLVER = token -> "good-token".equals(token) ? 7L : null;

    private final RealtimeHandshakeInterceptor interceptor = new RealtimeHandshakeInterceptor(RESOLVER);

    @Test
    void 没有Authorization头时401拒绝() {
        ServerHttpResponse response = mock(ServerHttpResponse.class);
        HttpHeaders responseHeaders = stubResponseHeaders(response);

        boolean accepted = interceptor.beforeHandshake(requestWith(null), response, null, new HashMap<>());

        assertThat(accepted).isFalse();
        verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
        assertThat(responseHeaders.getFirst(HttpHeaders.WWW_AUTHENTICATE))
            .as("401 必须带 challenge 头（RFC 9110）：缺它时 JSR-356 客户端只给出半截抱怨，拒绝不是一个可读的错误")
            .isEqualTo("Bearer");
    }

    @Test
    void 坏token同样401拒绝() {
        ServerHttpResponse response = mock(ServerHttpResponse.class);
        HttpHeaders responseHeaders = stubResponseHeaders(response);

        boolean accepted = interceptor.beforeHandshake(requestWith("bad-token"), response, null, new HashMap<>());

        assertThat(accepted).isFalse();
        verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
        assertThat(responseHeaders.getFirst(HttpHeaders.WWW_AUTHENTICATE))
            .as("坏 token 与没 token 走同一个 401 分支，challenge 头不得漏")
            .isEqualTo("Bearer");
    }

    @Test
    void 好token放行且userId进attributes() {
        ServerHttpResponse response = mock(ServerHttpResponse.class);
        Map<String, Object> attributes = new HashMap<>();

        boolean accepted = interceptor.beforeHandshake(requestWith("good-token"), response, null, attributes);

        assertThat(accepted).isTrue();
        assertThat(attributes)
            .as("handler 按这个键读 userId 登记连接；键名对不上连接能建立但永远收不到事件")
            .containsEntry(RealtimeHandshakeInterceptor.USER_ID_ATTRIBUTE, 7L);
    }

    /** mock 的 {@code getHeaders()} 默认返回 null：挂一个真 HttpHeaders 上去，既当替身也当捕获器。 */
    private static HttpHeaders stubResponseHeaders(ServerHttpResponse response) {
        HttpHeaders headers = new HttpHeaders();
        when(response.getHeaders()).thenReturn(headers);
        return headers;
    }

    private static ServerHttpRequest requestWith(String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.set(HttpHeaders.AUTHORIZATION, token);
        }
        ServerHttpRequest request = mock(ServerHttpRequest.class);
        when(request.getHeaders()).thenReturn(headers);
        return request;
    }
}
