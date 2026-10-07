package com.virtheart.palink.core.k8s;

import com.virtheart.palink.core.sandbox.SandboxProperties;
import com.virtheart.palink.entity.K8sCluster;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 客户端工厂要解决 vhsys 留的两个洞：每次调用都新建客户端、建出来的客户端没人关。
 *
 * <p>四条断言各钉一件事：同一行复用（不新建）、update_time 变了必须换（新凭据不能沿用旧连接）、
 * 超出容量时最久未用的被关闭（否则连接池与线程一路泄漏）、
 * 入库派生的地址与 kubeconfig 现解出的不一致时拒绝使用（否则等于替别人执行请求）。
 *
 * <p>缓存键用 conn_code + update_time，不再建一列版本号：MySQL 的 ON UPDATE 已保证改一行必变。
 */
class K8sClientFactoryTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

    private static final String KUBECONFIG = """
        apiVersion: v1
        kind: Config
        current-context: c
        clusters: [{name: c, cluster: {server: "https://127.0.0.1:6443"}}]
        contexts: [{name: c, context: {cluster: c}}]
        users: [{name: c, user: {}}]
        """;

    private final CredentialCipher cipher = cipher();

    private static CredentialCipher cipher() {
        SandboxProperties properties = new SandboxProperties();
        properties.setMasterKey(KEY);
        return new CredentialCipher(properties);
    }

    private static String cipherText() {
        return cipher().encrypt(KUBECONFIG.getBytes(StandardCharsets.UTF_8));
    }

    private static K8sCluster cluster(String connCode, LocalDateTime updateTime, String apiServerUrl) {
        K8sCluster row = new K8sCluster();
        row.setConnCode(connCode);
        row.setApiServerUrl(apiServerUrl);
        row.setDefaultNamespace("palink-sandbox");
        row.setKubeconfigCipher(cipherText());
        row.setConnectTimeoutMs(5000);
        row.setRequestTimeoutMs(30000);
        row.setUpdateTime(updateTime);
        return row;
    }

    /** 每次 build 记一个 mock，close() 用 verify 看。 */
    private static final class Recorder {

        final List<KubernetesClient> built = new ArrayList<>();

        KubernetesClient build(Config config) {
            KubernetesClient client = mock(KubernetesClient.class);
            built.add(client);
            return client;
        }
    }

    @Test
    void 同一行两次取到的是同一个客户端() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);
        K8sCluster row = cluster("orb", LocalDateTime.of(2026, 10, 7, 1, 0, 0), "https://127.0.0.1:6443/");

        KubernetesClient first = factory.clientFor(row);
        KubernetesClient second = factory.clientFor(row);

        assertThat(second).isSameAs(first);
        assertThat(recorder.built).hasSize(1);
    }

    @Test
    void 改过配置时间戳变了就要换客户端() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);

        factory.clientFor(cluster("orb", LocalDateTime.of(2026, 10, 7, 1, 0, 0), "https://127.0.0.1:6443/"));
        factory.clientFor(cluster("orb", LocalDateTime.of(2026, 10, 7, 2, 0, 0), "https://127.0.0.1:6443/"));

        assertThat(recorder.built).hasSize(2);
    }

    @Test
    void 超出容量时最久未用的被关闭() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 2, recorder::build);

        factory.clientFor(cluster("a", LocalDateTime.now(), "https://127.0.0.1:6443/"));
        factory.clientFor(cluster("b", LocalDateTime.now(), "https://127.0.0.1:6443/"));
        factory.clientFor(cluster("c", LocalDateTime.now(), "https://127.0.0.1:6443/"));

        assertThat(recorder.built).hasSize(3);
        verify(recorder.built.get(0)).close();     // 驱逐的是最早那个

        factory.close();
        verify(recorder.built.get(1)).close();
        verify(recorder.built.get(2)).close();
    }

    @Test
    void 库里派生的地址与kubeconfig现解出的不一致时拒绝() {
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, new Recorder()::build);

        assertThatThrownBy(() -> factory.clientFor(
            cluster("orb", LocalDateTime.now(), "https://evil.example.com:6443/")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("重新登记");
    }
}
