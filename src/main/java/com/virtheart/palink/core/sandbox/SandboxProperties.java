package com.virtheart.palink.core.sandbox;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 沙盒可调项。镜像、命名空间、超时都在配置里，档位本身是枚举（spec §3.1）。
 *
 * <p>{@code masterKey} 是 kubeconfig 的 AES-GCM 主密钥（base64，32 字节），只从环境变量注入，
 * 不进仓库也不进库；它为空时 CredentialCipher 直接拒绝构造，不做"开发期先明文"的降级。
 */
@Getter
@Setter
// 不用 @Data：生成的 toString 会把 masterKey 一起打出来，而它只该存在于启动参数里
@ToString(exclude = "masterKey")
@Component
@ConfigurationProperties(prefix = "palink.sandbox")
public class SandboxProperties {

    /** 沙盒 Pod 的命名空间。 */
    private String namespace = "palink-sandbox";

    /** DEV 档镜像引用，必须 amd64+arm64 双架构。 */
    private String image = "palink-sandbox-dev:local";

    /** Pod 内 HTTP agent 的端口。 */
    private int agentPort = 8000;

    /** 等 Pod 就绪 + /healthz 通的超时秒数。 */
    private long podReadyTimeoutSeconds = 120L;

    /** 单次 exec 的默认超时秒数，模型可以传更小的值。 */
    private long execTimeoutSeconds = 60L;

    /** stdout/stderr 各自截断上限，字节。 */
    private int stdoutLimitBytes = 64 * 1024;

    /** 兜底扫描间隔毫秒。 */
    private long reaperIntervalMs = 60_000L;

    /** 集群凭据主密钥，base64 编码的 32 字节。 */
    private String masterKey = "";
}
