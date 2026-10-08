package com.virtheart.palink.core.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.virtheart.palink.core.realtime.RealtimeHandshakeInterceptor;
import com.virtheart.palink.core.realtime.RealtimeWebSocketHandler;
import jakarta.websocket.server.ServerContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.SockJsServiceRegistration;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistration;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.description;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 注册形状的轻量钉法：不启容器（容器级验证交给 Task 4 的门控真跑），用记录器替身接住
 * {@code registerWebSocketHandlers} 的注册结果，再补三条配置口径：{@code /ws} 在 Sa-Token
 * 排除清单里、空闲超时 90 秒（spec §3.1）、容器工厂在 mock 上下文里跳过而不是拒掉上下文。
 *
 * <p>钉住的实事各自有坏法：{@code @EnableWebSocket} 掉了端点不装配；路径串写错客户端连 404；
 * 拦截器漏挂则端点变成"谁都能连"的开放口（{@code /ws} 已排除在 Sa-Token 的 MVC 拦截之外）——
 * 注册形状本身就承担鉴权完整性。超时改小了会把正常发呆的客户端误杀（客户端 30 秒才一个 ping）；
 * 超时不落真容器（或容器工厂在 mock 环境里抛）则分别是"配置形同虚设"与"PalinkApplicationTests 直接红"。
 */
class WebSocketConfigTest {

    private static final String SERVER_CONTAINER_ATTRIBUTE = "jakarta.websocket.server.ServerContainer";

    /** 降级分支的 warn 由 mock 上下文用例按设计触发（"跳过 + 一条 warn"，不是静默）：收进内存，裸跑输出保持干净。 */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);     // 只收进内存里的列表，不把 warn 刷进裸跑输出
    }

    @AfterEach
    void tearDown() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(WebSocketConfig.class);
    }

    @Test
    void 端点注册在ws路径且带握手拦截器() {
        RealtimeWebSocketHandler handler = mock(RealtimeWebSocketHandler.class);
        RealtimeHandshakeInterceptor interceptor = mock(RealtimeHandshakeInterceptor.class);
        RecordingRegistry registry = new RecordingRegistry();

        new WebSocketConfig(handler, interceptor).registerWebSocketHandlers(registry);

        assertThat(WebSocketConfig.class.isAnnotationPresent(EnableWebSocket.class))
            .as("没有 @EnableWebSocket 这个端点根本不会被装配")
            .isTrue();
        assertThat(registry.handler).isSameAs(handler);
        assertThat(registry.paths).containsExactly("/ws");
        assertThat(registry.interceptors)
            .as("拦截器是 /ws 唯一鉴权点，漏挂等于开放口")
            .containsExactly(interceptor);
    }

    @Test
    void ws在SaToken排除清单里() {
        assertThat(SaTokenConfig.EXCLUDED_PATHS)
            .as("不排除的话 Sa-Token 的 MVC 拦截器会把握手当匿名请求顶掉；WS 不是控制器，加不了 @SaIgnore")
            .contains("/ws");
        assertThat(SaTokenConfig.EXCLUDED_PATHS)
            .as("六条既有排除路径必须仍在：掉一条只会以行为回归冒出来，比如丢 /error 后错误渲染变成 MVC 401")
            .containsAll(List.of(
                "/v3/api-docs",
                "/v3/api-docs.yaml",
                "/v3/api-docs/**",
                "/swagger-ui.html",
                "/swagger-ui/**",
                "/error"));
    }

    @Test
    void 空闲超时90秒() {
        WebSocketConfig config = new WebSocketConfig(
            mock(RealtimeWebSocketHandler.class), mock(RealtimeHandshakeInterceptor.class));

        assertThat(config.webSocketContainer().getMaxSessionIdleTimeout())
            .as("spec §3.1：90 秒 = 客户端 30 秒 ping 的三倍余量")
            .isEqualTo(90_000L);
    }

    @Test
    void mock上下文没有容器属性时跳过而不是拒掉上下文() {
        WebSocketConfig.MockSafeServerContainerFactoryBean container = new WebSocketConfig.MockSafeServerContainerFactoryBean();
        container.setMaxSessionIdleTimeout(90_000L);
        container.setServletContext(new MockServletContext());

        assertThatCode(container::afterPropertiesSet)
            .as("mock web 环境拿不到真 ServerContainer；原类在这里 Assert 失败，PalinkApplicationTests 整类红（实测）")
            .doesNotThrowAnyException();

        assertThat(logs.list)
            .filteredOn(event -> event.getLevel() == Level.WARN)
            .as("降级不是静默：跳过时恰好留一条 warn（生产 javadoc 明示的'跳过 + 一条 warn'）")
            .singleElement()
            .satisfies(event -> assertThat(event.getFormattedMessage()).contains(SERVER_CONTAINER_ATTRIBUTE));
    }

    @Test
    void 真容器属性在时空闲超时落到ServerContainer() {
        ServerContainer serverContainer = mock(ServerContainer.class);
        MockServletContext servletContext = new MockServletContext();
        servletContext.setAttribute(SERVER_CONTAINER_ATTRIBUTE, serverContainer);
        WebSocketConfig.MockSafeServerContainerFactoryBean container = new WebSocketConfig.MockSafeServerContainerFactoryBean();
        container.setMaxSessionIdleTimeout(90_000L);
        container.setServletContext(servletContext);

        container.afterPropertiesSet();

        verify(serverContainer, description("跳过那一支只该在拿不到容器时走；真容器上超时必须真的落下去，不能静默作废"))
            .setDefaultMaxSessionIdleTimeout(90_000L);
    }

    /** 记录器替身：接住 {@code addHandler + addInterceptors}，逐字记下注册结果。 */
    private static final class RecordingRegistry implements WebSocketHandlerRegistry {

        private WebSocketHandler handler;
        private String[] paths = new String[0];
        private final List<HandshakeInterceptor> interceptors = new ArrayList<>();

        @Override
        public WebSocketHandlerRegistration addHandler(WebSocketHandler handler, String... paths) {
            this.handler = handler;
            this.paths = paths;
            return new RecordingRegistration(interceptors);
        }
    }

    /** 链式调用的落地处；本测试不碰的口子一律当场抛，将来改了注册方式这里立刻红。 */
    private static final class RecordingRegistration implements WebSocketHandlerRegistration {

        private final List<HandshakeInterceptor> interceptors;

        private RecordingRegistration(List<HandshakeInterceptor> interceptors) {
            this.interceptors = interceptors;
        }

        @Override
        public WebSocketHandlerRegistration addHandler(WebSocketHandler handler, String... paths) {
            throw new UnsupportedOperationException("本测试不碰多 handler 共享配置口");
        }

        @Override
        public WebSocketHandlerRegistration setHandshakeHandler(HandshakeHandler handshakeHandler) {
            throw new UnsupportedOperationException("本测试不碰自定义握手处理器");
        }

        @Override
        public WebSocketHandlerRegistration addInterceptors(HandshakeInterceptor... interceptors) {
            this.interceptors.addAll(List.of(interceptors));
            return this;
        }

        @Override
        public WebSocketHandlerRegistration setAllowedOrigins(String... origins) {
            throw new UnsupportedOperationException("本测试不碰来源白名单（移动端无 Origin 头）");
        }

        @Override
        public WebSocketHandlerRegistration setAllowedOriginPatterns(String... originPatterns) {
            throw new UnsupportedOperationException("本测试不碰来源白名单（移动端无 Origin 头）");
        }

        @Override
        public SockJsServiceRegistration withSockJS() {
            throw new UnsupportedOperationException("本测试不碰 SockJS（我们没开）");
        }
    }
}
