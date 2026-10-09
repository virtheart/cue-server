package com.virtheart.palink.core.file;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 对象存储可调项。字段名不写厂商——同一套键既服务 S3 兼容端点，也服务将来可能的原生实现。
 *
 * <p>不在这里给默认值：默认值只写在 {@code application.yaml} 的占位符里，落两份就会漂移
 * （{@code storage.endpoint} 就是"以后换域名要改的那一处"，库里与端上都不该再有它）。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "storage")
public class StorageProperties {

    /** 服务地址，控制面与数据面同一个 host，如 {@code https://oss.virtheart.com}。 */
    private String endpoint;

    /** 桶名。path-style 下它是 URL 的一段，原生风格实现里它只出现在写入与管理的请求参数里。 */
    private String bucket;

    /** 签名区域，SDK 要求非空；换厂商时这是少数要跟着改的值之一。 */
    private String region;

    /** 访问密钥 ID，空表示未配置。 */
    private String accessKey;

    /** 访问密钥，空表示未配置。 */
    private String secretKey;

    /** 头像与内置默认图的链接有效期：这类图本来就是给对方看的，签长一点换的是"不用反复重取"。 */
    private Duration avatarTtl;

    /** 聊天图片与用户文件的链接有效期：这类是用户内容，签短一点换的是"链接外泄窗口小"。 */
    private Duration contentTtl;
}
