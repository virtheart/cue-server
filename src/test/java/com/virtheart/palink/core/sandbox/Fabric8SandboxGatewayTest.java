package com.virtheart.palink.core.sandbox;

import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 网关里真正需要测的是"打出去的请求长什么样"和"非 2xx 怎么办"，Pod 生命周期不是（那是 K8s 的事，
 * 交给门控测试）。
 *
 * <p>URL 形状要钉：port-forward 与 exec 那两条流式通道都换掉了，路径拼错会以 404 收场，
 * 而 404 看起来很像"沙箱没起来"，排查成本全压在日志上。
 *
 * <p>超时语义也要钉：给 agent 的 timeout_seconds 必须比 HTTP 层的等待小，
 * 反过来的话容器里还在跑、客户端先断开，下一次执行会撞上还没结束的进程。
 */
class Fabric8SandboxGatewayTest {

    private static K8sCluster cluster() {
        K8sCluster row = new K8sCluster();
        row.setConnCode("orbstack");
        row.setApiServerUrl("https://127.0.0.1:6443");
        return row;
    }

    private static SandboxHandle handle() {
        return new SandboxHandle("palink-sandbox", "sbx-a3-s9", "uid-1");
    }

    /** 造一个把 HttpClient 与请求都录下来的夹具。 */
    private static final class Fixture {

        final io.fabric8.kubernetes.client.http.HttpClient http =
            mock(io.fabric8.kubernetes.client.http.HttpClient.class);

        final io.fabric8.kubernetes.client.http.HttpRequest.Builder request =
            mock(io.fabric8.kubernetes.client.http.HttpRequest.Builder.class,
                org.mockito.Mockito.RETURNS_SELF);

        final KubernetesClient client = mock(KubernetesClient.class);

        /** {@code client.pods()} 返回的那个操作面（同一个实例，链式 stub 才接得上）。 */
        @SuppressWarnings("unchecked")
        final io.fabric8.kubernetes.client.dsl.MixedOperation<
            io.fabric8.kubernetes.api.model.Pod,
            io.fabric8.kubernetes.api.model.PodList,
            io.fabric8.kubernetes.client.dsl.PodResource> pods =
            mock(io.fabric8.kubernetes.client.dsl.MixedOperation.class);

        /** Pod 侧那条链：{@code pods().inNamespace(..).withName(..)} 落在这个 mock 上。 */
        @SuppressWarnings("unchecked")
        final io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<
            io.fabric8.kubernetes.api.model.Pod,
            io.fabric8.kubernetes.api.model.PodList,
            io.fabric8.kubernetes.client.dsl.PodResource> scoped =
            mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);

        final io.fabric8.kubernetes.client.dsl.PodResource pod =
            mock(io.fabric8.kubernetes.client.dsl.PodResource.class);

        @SuppressWarnings("unchecked")
        void respond(int code, String body) {
            HttpResponse<String> response = mock(HttpResponse.class);
            when(response.code()).thenReturn(code);
            when(response.body()).thenReturn(body);
            when(http.sendAsync(any(HttpRequest.class), any(Class.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
        }

        @SuppressWarnings("unchecked")
        Fixture() {
            when(client.getHttpClient()).thenReturn(http);
            when(http.newHttpRequestBuilder()).thenReturn(request);
            when(request.build()).thenReturn(mock(HttpRequest.class));
            // 实测（fabric8 7.8.0 + Vert.x 后端）uri(String) 只认绝对地址：相对路径会以
            // java.net.MalformedURLException: no protocol 当场炸，所以这里得给它一个 master
            when(client.getMasterUrl()).thenReturn(url("https://127.0.0.1:6443"));
            when(client.pods()).thenReturn(pods);
            when(pods.inNamespace(org.mockito.ArgumentMatchers.anyString())).thenReturn(scoped);
            when(scoped.withName(org.mockito.ArgumentMatchers.anyString())).thenReturn(pod);
            when(scoped.resource(org.mockito.ArgumentMatchers.any())).thenReturn(pod);
        }
    }

    private static java.net.URL url(String value) {
        try {
            return java.net.URI.create(value).toURL();
        }
        catch (java.net.MalformedURLException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    @Test
    void exec打到pod_proxy路径并带上端口() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"exit_code\":0,\"stdout\":\"42\",\"stderr\":\"\",\"truncated\":false}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        ExecResult result = gateway.exec(cluster(), handle(), "python3 -c 'print(6*7)'", 60L);

        ArgumentCaptor<String> uri = ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(fixture.request).uri(uri.capture());
        assertThat(uri.getValue())
            .endsWith("/api/v1/namespaces/palink-sandbox/pods/sbx-a3-s9:8000/proxy/exec");
        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("42");
    }

    @Test
    void 超时秒数同时写进入参JSON与HTTP等待() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\",\"truncated\":false}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        gateway.exec(cluster(), handle(), "sleep 1", 7L);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(fixture.request).post(org.mockito.ArgumentMatchers.eq("application/json"),
            body.capture());
        assertThat(body.getValue()).contains("\"timeout_seconds\":7");

        ArgumentCaptor<Long> wait = ArgumentCaptor.forClass(Long.class);
        org.mockito.Mockito.verify(fixture.request)
            .timeout(wait.capture(), org.mockito.ArgumentMatchers.eq(java.util.concurrent.TimeUnit.SECONDS));
        // 等待 = 容器内超时 + 余量，且余量存在（不是相等）
        assertThat(wait.getValue()).isGreaterThan(7L).isLessThanOrEqualTo(17L);
    }

    @Test
    void 非2xx转成明确的执行失败而不是静默返回空() {
        Fixture fixture = new Fixture();
        fixture.respond(500, "{\"ok\":false,\"detail\":\"boom\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "false", 5L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("500")
            .hasMessageContaining("boom");
    }

    @Test
    void 截断标记要如实带出去() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"exit_code\":0,\"stdout\":\"long\",\"stderr\":\"\",\"truncated\":true}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThat(gateway.exec(cluster(), handle(), "yes", 5L).truncated()).isTrue();
    }

    // ---- 下面这批是 Task 11 复核指回本任务的六条，以及现场探针挣来的两条 ----

    /**
     * 路径形状按字面钉住（{@code proxyPath} 是纯函数，不用 mock），绝对地址也钉一条：
     * fabric8 7.8.0 + Vert.x 后端实测只认绝对地址——把 {@code /api/v1/...} 直接交给
     * {@code uri(String)} 会在 sendAsync 里抛 {@code java.net.MalformedURLException: no protocol}，
     * 而 mocked 的 HttpClient 看不出这件事，所以字面形状与"必须带 master"两条都要在库里。
     */
    @Test
    void 代理路径形状与绝对地址各钉一条() {
        assertThat(Fabric8SandboxGateway.proxyPath(handle(), "/exec", 8000))
            .isEqualTo("/api/v1/namespaces/palink-sandbox/pods/sbx-a3-s9:8000/proxy/exec");
        // masterUrl 带结尾斜杠（fabric8 实测就是 "https://127.0.0.1:26443/"），拼出来不许有双斜杠
        assertThat(Fabric8SandboxGateway.absoluteUrl("https://127.0.0.1:6443/",
            Fabric8SandboxGateway.proxyPath(handle(), "/exec", 8000)))
            .isEqualTo("https://127.0.0.1:6443/api/v1/namespaces/palink-sandbox/pods/sbx-a3-s9:8000/proxy/exec");
        assertThat(Fabric8SandboxGateway.absoluteUrl("https://127.0.0.1:6443",
            "/api/v1/x")).isEqualTo("https://127.0.0.1:6443/api/v1/x");

        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\",\"truncated\":false}");
        new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .exec(cluster(), handle(), "true", 5L);
        ArgumentCaptor<String> uri = ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(fixture.request).uri(uri.capture());
        assertThat(uri.getValue()).startsWith("https://127.0.0.1:6443/api/v1/namespaces/");
    }

    /**
     * agent 的 4xx 是"这条指令的问题"（README 的错误分档表），不许冒充沙箱级：
     * 上一版把任何非 2xx 都读成"沙箱没了"，模型少打一个字符就变成重建 Pod。
     */
    @Test
    void agent的4xx是工具级失败而不是沙箱死了() {
        Fixture fixture = new Fixture();
        fixture.respond(400, "{\"ok\":false,\"detail\":\"path 越出工作目录：../../etc/passwd\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "cat ../../etc/passwd", 5L))
            .isInstanceOf(SandboxInstructionException.class)
            .isNotInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("400")
            .hasMessageContaining("越出工作目录");
    }

    /**
     * 404 有两个来源，档位不一样：agent 说"没这条路由"（{"ok":false,"detail":…}）是工具级，
     * API Server 说"没有这个 Pod"（{"kind":"Status",…}）是沙箱级——后者要是也按工具级报，
     * Pod 被节点驱逐后模型会一直重试一条没人执行的命令。
     */
    @Test
    void API_Server的4xx仍算沙箱级() {
        Fixture fixture = new Fixture();
        fixture.respond(404, "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\","
            + "\"message\":\"pods \\\"sbx-a3-s9\\\" not found\",\"reason\":\"NotFound\",\"code\":404}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "true", 5L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("404");
    }

    /** 连不上/读超时（README 的"没有 HTTP 语义"那一档）是沙箱级。 */
    @Test
    void 连不上算沙箱级() {
        Fixture fixture = new Fixture();
        when(fixture.http.sendAsync(any(HttpRequest.class), any(Class.class)))
            .thenReturn(CompletableFuture.failedFuture(new java.io.IOException("connection reset")));
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "true", 5L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("connection reset");
    }

    /**
     * sandbox busy：串行锁 5 秒排不到。它是"换一个时刻再发一次"的工具级失败，
     * 既不是沙箱死了，也不该让模型以为自己写错了命令。
     */
    @Test
    void sandbox_busy是可重试的工具级失败() {
        Fixture fixture = new Fixture();
        fixture.respond(400, "{\"ok\":false,\"detail\":\"sandbox busy\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "pip install foo", 5L))
            .isInstanceOf(SandboxInstructionException.class)
            .extracting(t -> ((SandboxInstructionException) t).retryable()).isEqualTo(true);
    }

    /** 机器可读位优先：detail 换了措辞也认（镜像与网关不必同版本发布）。 */
    @Test
    void busy的机器可读位也算可重试() {
        Fixture fixture = new Fixture();
        fixture.respond(400, "{\"ok\":false,\"detail\":\"执行锁没排到\",\"code\":\"busy\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "pip install foo", 5L))
            .isInstanceOf(SandboxInstructionException.class)
            .extracting(t -> ((SandboxInstructionException) t).retryable()).isEqualTo(true);
    }

    /** 普通 400（越界、文件不存在）不可重试：重试十次也是同一个答案。 */
    @Test
    void 普通400不可重试() {
        Fixture fixture = new Fixture();
        fixture.respond(400, "{\"ok\":false,\"detail\":\"FileNotFoundError: nope.txt\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.readFile(cluster(), handle(), "nope.txt"))
            .isInstanceOf(SandboxInstructionException.class)
            .extracting(t -> ((SandboxInstructionException) t).retryable()).isEqualTo(false);
    }

    /**
     * 就绪判据不是"agent 能答话"：/healthz 的 ok 只代表进程活着，档位承诺的运行时
     * （python/node）看得见才算真就绪——否则 Task 13 会在一 Node 不在 PATH 的容器里装包，
     * 失败原因要到那时才冒出来。
     */
    @Test
    void healthz只有ok不算就绪() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"python\":\"\",\"node\":\"\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties(), 1L);

        assertThatThrownBy(() -> gateway.waitReady(cluster(), handle(), 5L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("node");
    }

    /** 反面对照：字段齐了才放行。少这条的话，上一条把健康也判死的写法照样绿。 */
    @Test
    void 运行时字段齐了才算就绪() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"python\":\"3.12.15\",\"node\":\"22.14.0\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties(), 1L);

        gateway.waitReady(cluster(), handle(), 5L);
        org.mockito.Mockito.verify(fixture.pod).waitUntilReady(5L, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * 客户端建不起来（缺 update_time / 地址漂移 / 解不开密文）要说清是哪个集群。
     *
     * <p>底层异常自己的消息里<b>故意不带</b>集群名（真实情况就是这样：{@code CipherFailure} 与
     * fabric8 的异常只说自己那件事）——带着的话，"网关原样把 cause 抛出去"的写法也照样绿，
     * 那这条断言就不是在验包装而是在验运气。
     */
    @Test
    void 集群客户端建不起来要把集群名带出来() {
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(cluster -> {
            throw new IllegalStateException("kubeconfig 与入库时派生的地址不一致，请重新登记");
        }, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "true", 5L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("orbstack")
            .hasMessageContaining("地址不一致");
    }

    /**
     * 线路体积：agent 只保证字段值 ≤ 64 KiB，响应体还能被 ensure_ascii 顶到约两倍，
     * 而 /files/write 的入参侧根本没有上限（README 把"再限一层"划给本任务）。
     * 超限按工具级拒绝并且不发请求——一次 5 MiB 的写入挤爆的是整个 Pod 的临时存储。
     */
    @Test
    void 写入超过网关上限就地拒绝且不发请求() {
        Fixture fixture = new Fixture();
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.writeFile(cluster(), handle(), "big.txt", "x".repeat(5 * 1024 * 1024)))
            .isInstanceOf(SandboxInstructionException.class)
            .hasMessageContaining("上限");
        org.mockito.Mockito.verify(fixture.http, org.mockito.Mockito.never())
            .sendAsync(any(HttpRequest.class), any(Class.class));
    }

    /** 执行输出这一侧同样再限一层：按字节切、不劈开多字节字符、truncated 如实置位。 */
    @Test
    void 执行输出按网关上限再截一层() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"exit_code\":0,\"stdout\":\"啊啊啊\",\"stderr\":\"\",\"truncated\":false}");
        SandboxProperties properties = new SandboxProperties();
        properties.setStdoutLimitBytes(8);          // 三个"啊"是 9 字节，切点落在续字节上
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, properties);

        ExecResult result = gateway.exec(cluster(), handle(), "echo 啊啊啊", 5L);
        assertThat(result.stdout().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(8);
        assertThat(result.stdout()).doesNotContain("\uFFFD");
        assertThat(result.truncated()).isTrue();
    }

    /** tailLogs 的形参不是摆设：healthz 不通时那一档要多少行由调用方定。 */
    @Test
    void tailLogs按传进来的行数取尾() {
        Fixture fixture = new Fixture();
        io.fabric8.kubernetes.client.dsl.PrettyLoggable tailer =
            mock(io.fabric8.kubernetes.client.dsl.PrettyLoggable.class);
        when(fixture.pod.tailingLines(7)).thenReturn(tailer);
        when(tailer.getLog()).thenReturn("ModuleNotFoundError: no module named 'foo'");

        assertThat(new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .tailLogs(cluster(), handle(), 7)).contains("ModuleNotFoundError");
        org.mockito.Mockito.verify(fixture.pod).tailingLines(7);
    }

    /** 行数不给（0/负数）时退回默认那一档，别让回收器拿到空串。 */
    @Test
    void 行数缺省时取LOG_TAIL_LINES行() {
        Fixture fixture = new Fixture();
        io.fabric8.kubernetes.client.dsl.PrettyLoggable tailer =
            mock(io.fabric8.kubernetes.client.dsl.PrettyLoggable.class);
        when(fixture.pod.tailingLines(60)).thenReturn(tailer);
        when(tailer.getLog()).thenReturn("started");

        new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .tailLogs(cluster(), handle(), 0);
        org.mockito.Mockito.verify(fixture.pod).tailingLines(60);
    }

    /** 对账用的那一半：Pod 在不在，读的是 get() 是否为空。 */
    @Test
    void podGone读的是get是否为空() {
        Fixture fixture = new Fixture();
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThat(gateway.podGone(cluster(), handle())).isTrue();
        when(fixture.pod.get()).thenReturn(new io.fabric8.kubernetes.api.model.Pod());
        assertThat(gateway.podGone(cluster(), handle())).isFalse();
    }

    /** 建 Pod 用的是账本行（镜像/命名空间/Pod 名），UID 要带回来——没有它就对不了账。 */
    @Test
    void createPod用账本行建并把UID带回来() {
        Fixture fixture = new Fixture();
        when(fixture.pod.create()).thenReturn(new io.fabric8.kubernetes.api.model.PodBuilder()
            .withNewMetadata().withUid("uid-42").endMetadata().build());
        Sandbox row = new Sandbox();
        row.setAgentId(3L);
        row.setNamespace("palink-sandbox");
        row.setPodName("sbx-a3-s9");
        row.setImage("palink-sandbox-dev:local");
        row.setCpuMillis(1000);
        row.setMemoryMb(1024);

        SandboxHandle handle = new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .createPod(cluster(), row);

        ArgumentCaptor<io.fabric8.kubernetes.api.model.Pod> submitted =
            ArgumentCaptor.forClass(io.fabric8.kubernetes.api.model.Pod.class);
        org.mockito.Mockito.verify(fixture.scoped).resource(submitted.capture());
        org.mockito.Mockito.verify(fixture.pods).inNamespace("palink-sandbox");
        assertThat(submitted.getValue().getSpec().getContainers().get(0).getImage())
            .isEqualTo("palink-sandbox-dev:local");
        assertThat(handle.podUid()).isEqualTo("uid-42");
        assertThat(handle.namespace()).isEqualTo("palink-sandbox");
        assertThat(handle.podName()).isEqualTo("sbx-a3-s9");
    }

    /** 账本行没带 UID（建的时候服务端没回）时是空串，不是 null——那一列 NOT NULL。 */
    @Test
    void 建出来的Pod没带UID时是空串() {
        Fixture fixture = new Fixture();
        when(fixture.pod.create()).thenReturn(new io.fabric8.kubernetes.api.model.Pod());
        Sandbox row = new Sandbox();
        row.setAgentId(3L);
        row.setNamespace("palink-sandbox");
        row.setPodName("sbx-a3-s9");
        row.setImage("palink-sandbox-dev:local");
        row.setCpuMillis(1000);
        row.setMemoryMb(1024);

        assertThat(new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .createPod(cluster(), row).podUid()).isEmpty();
    }

    /** 删 Pod 是幂等的：不存在不算错，也不许顺手把 IO 失败咽掉。 */
    @Test
    void deletePod删的是这个名字且不等删除结果() {
        Fixture fixture = new Fixture();
        new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .deletePod(cluster(), handle());
        org.mockito.Mockito.verify(fixture.pod).delete();
    }
}
