package com.virtheart.palink.core.config;

import cn.dev33.satoken.annotation.SaIgnore;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.AnnotatedElementUtils;

import java.util.List;

/**
 * OpenAPI 文档元信息（springdoc-openapi 3.1.1，输出规范版本 3.1.0）。
 *
 * <p>安全方案的<b>键名和头名都取自 {@code sa-token.token-name}</b>，代码里不留第二份：改 yaml 后
 * 方案名、头名、说明文字一起变。
 *
 * <p>"哪个接口免 token"不另外声明，由 {@link SaIgnore} 推导：全局先声明所有操作都要 token，
 * 再在 {@link #saIgnoreSecurity()} 里把带 {@code @SaIgnore}（方法或所在类）的操作置为
 * {@code security: []}。这样文档和鉴权共用同一个事实来源，不会出现"代码放行了、文档说要 token"。
 */
@Configuration
public class OpenApiConfig {

    private final String tokenName;

    public OpenApiConfig(@Value("${sa-token.token-name}") String tokenName) {
        this.tokenName = tokenName;
    }

    @Bean
    public OpenAPI palinkOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("PA联界 服务端 API")
                        .version("v1")
                        .description("PA联界 个人智能体平台后端"))
                .components(new Components().addSecuritySchemes(tokenName,
                        new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name(tokenName)
                                .description("登录接口返回的 token，原样放在 " + tokenName + " 头，无 Bearer 前缀")))
                .addSecurityItem(new SecurityRequirement().addList(tokenName));
    }

    /**
     * 把 {@code @SaIgnore} 的接口在文档里标成无需认证（OpenAPI 的 {@code security: []}）。
     */
    @Bean
    public OperationCustomizer saIgnoreSecurity() {
        return (operation, handlerMethod) -> {
            boolean anonymous = handlerMethod.hasMethodAnnotation(SaIgnore.class)
                    || AnnotatedElementUtils.hasAnnotation(handlerMethod.getBeanType(), SaIgnore.class);
            if (anonymous) {
                operation.setSecurity(List.of());
            }
            return operation;
        };
    }
}
