package com.virtheart.palink.core.config;

import com.virtheart.palink.core.realtime.RealtimeHandshakeInterceptor;
import com.virtheart.palink.core.realtime.RealtimeWebSocketHandler;
import jakarta.servlet.ServletContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

/**
 * 实时通道端点。裸 WebSocketHandler，不是 STOMP：我们只需要服务端→客户端单向通知，
 * STOMP 的子协议/代理面一条都用不上。
 *
 * <p>不设 allowedOrigins：移动端 WS 客户端不发 Origin 头，浏览器之外的调用不受同源限制
 * （OriginHandshakeInterceptor 对无 Origin 的请求直接放行，spring-websocket 源码实测）；
 * 将来若加 Web 端，再把允许来源显式收紧。
 *
 * <p>空闲超时 90 秒：客户端 30 秒一个 ping，超时给三倍余量——一个"客户端没打招呼"的死连接
 * 最多占 90 秒的线程外资源，不需要更久。容器工厂用 mock 环境安全的子类
 * （见 {@link MockSafeServerContainerFactoryBean}）：PalinkApplicationTests 那类
 * {@code @SpringBootTest} 是 mock web 环境，原类会当场 Assert 把整个上下文拒掉（实测红）。
 */
@Slf4j
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final RealtimeWebSocketHandler handler;

    private final RealtimeHandshakeInterceptor interceptor;

    public WebSocketConfig(RealtimeWebSocketHandler handler, RealtimeHandshakeInterceptor interceptor) {
        this.handler = handler;
        this.interceptor = interceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws").addInterceptors(interceptor);
    }

    @Bean
    public ServletServerContainerFactoryBean webSocketContainer() {
        MockSafeServerContainerFactoryBean container = new MockSafeServerContainerFactoryBean();
        container.setMaxSessionIdleTimeout(90_000L);
        return container;
    }

    /**
     * mock 环境安全的容器工厂。
     *
     * <p>为什么要有这一层：原 {@code ServletServerContainerFactoryBean} 在 {@code afterPropertiesSet}
     * 里断言 servlet 上下文必有 {@code jakarta.websocket.server.ServerContainer} 属性，拿不到就把
     * 整个上下文拒绝掉——{@code @SpringBootTest} 默认的 mock web 环境（PalinkApplicationTests 实测）
     * 正是这种情况：没起真容器，属性没人放。真容器里属性必在（Boot 4.1.1 的
     * {@code WebSocketTomcatWebServerFactoryCustomizer} 往 Tomcat 注册了 WsSci，容器启动时放进上下文），
     * 所以这里只把"属性不在"这一种情况降级为跳过并留一条 warn——不是静默：
     * 真容器上缺属性意味着 WsSci 没跑，那时握手升级本身也会坏，日志得留痕。
     */
    static final class MockSafeServerContainerFactoryBean extends ServletServerContainerFactoryBean {

        private static final String SERVER_CONTAINER_ATTRIBUTE = "jakarta.websocket.server.ServerContainer";

        private ServletContext servletContext;

        @Override
        public void setServletContext(ServletContext servletContext) {
            this.servletContext = servletContext;
            super.setServletContext(servletContext);
        }

        @Override
        public void afterPropertiesSet() {
            if (servletContext == null || servletContext.getAttribute(SERVER_CONTAINER_ATTRIBUTE) == null) {
                log.warn("servlet 上下文里没有 {}（mock 环境或 WsSci 未跑），跳过 WebSocket 空闲超时配置",
                        SERVER_CONTAINER_ATTRIBUTE);
                return;
            }
            super.afterPropertiesSet();
        }
    }
}
