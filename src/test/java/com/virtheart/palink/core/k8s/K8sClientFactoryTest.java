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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 客户端工厂要解决 vhsys 留的两个洞：每次调用都新建客户端、建出来的客户端没人关。
 *
 * <p>断言分三组，每组钉一件会真出事的事：
 * <ul>
 *   <li>版本失效：同一行复用；update_time 一变（哪怕只差 1 毫秒）就换新的、旧的必须 close；
 *       行上没带 update_time 直接拒绝。</li>
 *   <li>生命周期：超容量按"最近用过"驱逐并 close；某集群换版本时只关它自己的旧客户端，
 *       别的集群不受影响（多集群是常态，Task 6 每轮都会逐个候选调一次）；invalidate 同理；
 *       close() 关掉全部且互不牵连；关不掉只留日志，绝不能把已关的客户端留在缓存里。</li>
 *   <li>入参与自检：行上的超时与命名空间要进 Config；地址不一致时拒绝且一个客户端都不建。</li>
 * </ul>
 *
 * <p>缓存键用 conn_code + update_time，不再建一列版本号：MySQL 的 ON UPDATE 已保证改一行必变。
 */
class K8sClientFactoryTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

    private static final String API = "https://127.0.0.1:6443/";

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

    /** 每次 build 记一个 mock 与它拿到的 Config，close() 用 verify 看。 */
    private static final class Recorder {

        final List<KubernetesClient> built = new ArrayList<>();

        final List<Config> configs = new ArrayList<>();

        KubernetesClient build(Config config) {
            KubernetesClient client = mock(KubernetesClient.class);
            built.add(client);
            configs.add(config);
            return client;
        }
    }

    @Test
    void 同一行两次取到的是同一个客户端() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);
        K8sCluster row = cluster("orb", LocalDateTime.of(2026, 10, 7, 1, 0, 0), API);

        KubernetesClient first = factory.clientFor(row);
        KubernetesClient second = factory.clientFor(row);

        assertThat(second).isSameAs(first);
        assertThat(recorder.built).hasSize(1);
    }

    @Test
    void 改过配置时间戳变了就要换客户端() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);

        factory.clientFor(cluster("orb", LocalDateTime.of(2026, 10, 7, 1, 0, 0), API));
        factory.clientFor(cluster("orb", LocalDateTime.of(2026, 10, 7, 2, 0, 0), API));

        assertThat(recorder.built).hasSize(2);
    }

    @Test
    void 同一秒内改两次也要换客户端() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);
        LocalDateTime t1 = LocalDateTime.of(2026, 10, 7, 1, 0, 0);
        LocalDateTime t2 = t1.withNano(1_000_000);

        KubernetesClient first = factory.clientFor(cluster("orb", t1, API));
        KubernetesClient second = factory.clientFor(cluster("orb", t2, API));

        assertThat(second).isNotSameAs(first);
        verify(first).close();
        assertThat(recorder.built).hasSize(2);
    }

    @Test
    void 没带更新时间就拒绝而不是折叠成同一个键() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);

        assertThatThrownBy(() -> factory.clientFor(cluster("orb", null, API)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("update_time");
        assertThat(recorder.built).isEmpty();
    }

    @Test
    void 超出容量时最久未用的被关闭() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 2, recorder::build);

        factory.clientFor(cluster("a", LocalDateTime.now(), API));
        factory.clientFor(cluster("b", LocalDateTime.now(), API));
        factory.clientFor(cluster("c", LocalDateTime.now(), API));

        assertThat(recorder.built).hasSize(3);
        verify(recorder.built.get(0)).close();     // 驱逐的是最早那个

        factory.close();
        verify(recorder.built.get(1)).close();
        verify(recorder.built.get(2)).close();
    }

    @Test
    void 驱逐看的是最近有没有用过而不是插入顺序() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 2, recorder::build);
        LocalDateTime now = LocalDateTime.now();

        KubernetesClient a = factory.clientFor(cluster("a", now, API));
        KubernetesClient b = factory.clientFor(cluster("b", now, API));
        assertThat(factory.clientFor(cluster("a", now, API))).isSameAs(a);   // 碰一下 a，让它变成最近用的
        factory.clientFor(cluster("c", now, API));

        verify(b).close();                        // 被驱逐的是 b
        verify(a, never()).close();               // 而不是插入最早的 a

        factory.close();
        verify(a).close();
    }

    @Test
    void 换版本要关掉本集群旧客户端而不碰另一个集群() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);
        LocalDateTime t1 = LocalDateTime.of(2026, 10, 7, 1, 0, 0);
        LocalDateTime t2 = LocalDateTime.of(2026, 10, 7, 2, 0, 0);

        KubernetesClient oldA = factory.clientFor(cluster("a", t1, API));
        KubernetesClient b = factory.clientFor(cluster("b", t1, API));

        KubernetesClient newA = factory.clientFor(cluster("a", t2, API));
        assertThat(newA).isNotSameAs(oldA);
        verify(oldA).close();                     // 旧的必须关，否则连接池与线程留着泄漏
        verify(b, never()).close();               // 另一个集群不该被牵连
        assertThat(recorder.built).hasSize(3);

        KubernetesClient newB = factory.clientFor(cluster("b", t2, API));
        assertThat(newB).isNotSameAs(b);
        verify(b).close();
        verify(newA, never()).close();
        assertThat(recorder.built).hasSize(4);
    }

    @Test
    void 按业务码失效时只关这个集群的客户端() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);
        LocalDateTime t1 = LocalDateTime.of(2026, 10, 7, 1, 0, 0);

        KubernetesClient a = factory.clientFor(cluster("a", t1, API));
        KubernetesClient aDash = factory.clientFor(cluster("a-b", t1, API));
        KubernetesClient ab = factory.clientFor(cluster("ab", t1, API));

        factory.invalidate("a");

        verify(a).close();
        verify(aDash, never()).close();           // 业务码不能靠前缀混进来
        verify(ab, never()).close();
        assertThat(factory.clientFor(cluster("a", t1, API))).isNotSameAs(a);   // 条目也确实从缓存摘走了
    }

    @Test
    void 行上的超时与命名空间要写进配置() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);
        K8sCluster row = cluster("orb", LocalDateTime.now(), API);
        row.setConnectTimeoutMs(1234);
        row.setRequestTimeoutMs(5678);

        factory.clientFor(row);

        assertThat(recorder.configs).hasSize(1);
        assertThat(recorder.configs.get(0).getConnectionTimeout()).isEqualTo(1234);
        assertThat(recorder.configs.get(0).getRequestTimeout()).isEqualTo(5678);
        assertThat(recorder.configs.get(0).getNamespace()).isEqualTo("palink-sandbox");

        K8sCluster blank = cluster("orb2", LocalDateTime.now(), API);
        blank.setDefaultNamespace("");
        factory.clientFor(blank);
        assertThat(recorder.configs.get(1).getNamespace()).isNotEqualTo("palink-sandbox");
    }

    @Test
    void 库里派生的地址与kubeconfig现解出的不一致时拒绝() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);

        assertThatThrownBy(() -> factory.clientFor(cluster("orb", LocalDateTime.now(), "https://evil.example.com:6443/")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("重新登记");
        assertThat(recorder.built).isEmpty();     // 拒掉就不该先建出客户端
    }

    @Test
    void 驱逐时关不掉只留日志不能把死客户端留在缓存里() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 2, recorder::build);
        LocalDateTime now = LocalDateTime.now();

        KubernetesClient a = factory.clientFor(cluster("a", now, API));
        doThrow(new IllegalStateException("连接池关不掉")).when(a).close();
        factory.clientFor(cluster("b", now, API));

        // 驱逐 a 时 close 抛异常：异常不许穿出 put，否则 a 已关却留在缓存里、缓存还在容量之外
        assertThatCode(() -> factory.clientFor(cluster("c", now, API))).doesNotThrowAnyException();
        assertThat(factory.clientFor(cluster("a", now, API))).isNotSameAs(a);
    }

    @Test
    void 销毁时一个关不掉其余照常关() {
        Recorder recorder = new Recorder();
        K8sClientFactory factory = new K8sClientFactory(cipher, 8, recorder::build);
        LocalDateTime now = LocalDateTime.now();

        KubernetesClient a = factory.clientFor(cluster("a", now, API));
        KubernetesClient b = factory.clientFor(cluster("b", now, API));
        doThrow(new IllegalStateException("连接池关不掉")).when(a).close();

        assertThatCode(factory::close).doesNotThrowAnyException();
        verify(b).close();
    }
}
