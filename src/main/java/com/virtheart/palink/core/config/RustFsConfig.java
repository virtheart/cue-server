package com.virtheart.palink.core.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;

/**
 * RustFS（S3 兼容）客户端。
 *
 * <p>走 AWS SDK 而不是自己签 S3 V4：签名规范、分块上传、错误码解析都是现成的，
 * 自己实现一份只会变成需要同步的第二套东西。
 *
 * <p>强制 path-style（{@code {endpoint}/{bucket}/{key}}）：RustFS 官方 Java SDK 文档就是这么要求的
 * （{@code forcePathStyle(true)}），本机实测也一致——该域名的证书不覆盖 {@code cue.oss.virtheart.com}
 * 这种子域名，virtual-host 风格直接 TLS 握手失败。
 */
@Slf4j
@Configuration
public class RustFsConfig {

    /**
     * 构造 S3 客户端。
     *
     * <p>密钥缺失时不拦启动：用匿名凭证把 bean 建出来，只在真正上传时报错，并记一条警告说明缺哪两个键——
     * 对象存储是可选能力，不该让没配密钥的开发机连服务都起不来。
     *
     * @param endpoint  服务地址，如 https://oss.virtheart.com
     * @param region    签名区域，RustFS 文档用 US_EAST_1；SDK 要求非空
     * @param accessKey 访问密钥 ID
     * @param secretKey 访问密钥
     */
    @Bean
    public S3Client s3Client(@Value("${rustfs.endpoint}") String endpoint,
                             @Value("${rustfs.region}") String region,
                             @Value("${rustfs.access-key}") String accessKey,
                             @Value("${rustfs.secret-key}") String secretKey) {
        boolean configured = !accessKey.isBlank() && !secretKey.isBlank();
        if (!configured) {
            log.warn("rustfs 未配置访问密钥，/file/upload 会失败；请在 CueServer/.env 补 RUSTFS_ACCESS_KEY 与 RUSTFS_SECRET_KEY");
        }
        return S3Client.builder()
                .region(Region.of(region))
                .endpointOverride(URI.create(endpoint))
                .forcePathStyle(true)
                .credentialsProvider(configured
                        ? StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey))
                        : AnonymousCredentialsProvider.create())
                .build();
    }
}
