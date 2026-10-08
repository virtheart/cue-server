package com.virtheart.palink.core.config;

import cn.dev33.satoken.interceptor.SaInterceptor;
import cn.dev33.satoken.stp.StpUtil;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * Sa-Token 拦截配置：默认<b>全部路径要求登录</b>。
 *
 * <p>分工原则：业务接口要不要匿名，由控制器自己用 {@code @SaIgnore} 声明（就近可读，改接口的人一眼看到），
 * 这里的 excludePathPatterns 只留给<b>加不了注解</b>的路径——springdoc 的文档端点、Spring 的 /error、
 * WS 端点（不是控制器，加不了 {@code @SaIgnore}）。
 *
 * <p>用 {@code /**} 兜住所有路径而不是逐个业务前缀，是为了 fail closed：以后新增控制器忘了加
 * {@code @SaIgnore}，结果是"要登录才能访问"，而不是"裸奔"。
 *
 * <p>请求携带 token 的头名取自 application.yaml 的 {@code sa-token.token-name}，值原样传，
 * 没有 Bearer 前缀。
 */
@Configuration
public class SaTokenConfig implements WebMvcConfigurer {

    /**
     * 排除清单。{@code /ws} 排除它是为了不让 MVC 拦截器把握手当匿名请求顶成 401——
     * WS 端点的鉴权在 {@code RealtimeHandshakeInterceptor} 里显式做（缺 token 同样 401，fail closed）。
     *
     * <p>抽成常量只为可断言：注册形状的测试直接读它，别去读源码字符串。
     */
    static final List<String> EXCLUDED_PATHS = List.of(
            "/v3/api-docs",
            "/v3/api-docs.yaml",
            "/v3/api-docs/**",
            "/swagger-ui.html",
            "/swagger-ui/**",
            "/error",
            "/ws");

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SaInterceptor(handle -> StpUtil.checkLogin()))
                .addPathPatterns("/**")
                .excludePathPatterns(EXCLUDED_PATHS.toArray(String[]::new));
    }
}
