package com.virtheart.palink.core.sandbox;

import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.RequestConfig;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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
 *
 * <p>还有一类是这一层对外承诺的<b>信封</b>：两档失败之外不许有别的东西逃出去——2xx 但 body 不是
 * agent 的形状（HTML、数组、K8s 的 Status、少了 exit_code）也要落在沙箱级里，
 * 而不是 {@code JSONException}／{@code ClassCastException}，也不是"一次没有输出的成功执行"。
 *
 * <p>{@link Fixture#respondTo} 按<b>路径尾缀</b>分派，且 {@code respond} 的兜底现在会认路：
 * 传一条夹具没准备的路径不会悄悄复用别的响应。GET 与 POST、{@code /healthz} 这个字面量、
 * 各档 HTTP 等待秒数都是这样钉住的。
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

        final HttpClient http = mock(HttpClient.class);

        /** {@code http.newBuilder()} 出来的那个派生口子（零重试的执行通道就从这儿 build）。 */
        final HttpClient.DerivedClientBuilder derived = mock(HttpClient.DerivedClientBuilder.class);

        final HttpRequest.Builder request =
            mock(HttpRequest.Builder.class, org.mockito.Mockito.RETURNS_SELF);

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

        /** 按路径尾缀分派的应答；{@code respond(..)} 那份是兜底。 */
        private final java.util.Map<String, HttpResponse<String>> bySuffix =
            new java.util.LinkedHashMap<>();

        private HttpResponse<String> fallback;

        /** 最近一次 {@code uri(..)} 收到的地址，{@code build()} 时抄到请求对象上。 */
        private final String[] lastUri = new String[1];

        @SuppressWarnings("unchecked")
        private static HttpResponse<String> response(int code, String body) {
            HttpResponse<String> response = mock(HttpResponse.class);
            when(response.code()).thenReturn(code);
            when(response.body()).thenReturn(body);
            return response;
        }

        /** 兜底：任何路径都答这个（老写法）。{@link #respondTo} 存在时优先按路径分派。 */
        void respond(int code, String body) {
            fallback = response(code, body);
        }

        /**
         * 只回答以 {@code suffix} 结尾的那条路径。
         *
         * <p>要这条是因为"respond 回答任何路径"的写法让 {@code /healthz} 的字面量、GET 与 POST
         * 这些事实根本没有被断言过——把 GET 写成 POST、把探针路径写成 {@code /readyz}，测试照样绿。
         */
        void respondTo(String suffix, int code, String body) {
            bySuffix.put(suffix, response(code, body));
        }

        /** 把 sendAsync 换成按路径查表。 */
        @SuppressWarnings("unchecked")
        void stubTransport() {
            when(http.sendAsync(any(HttpRequest.class), any(Class.class))).thenAnswer(invocation ->
                CompletableFuture.completedFuture(pick(invocation.getArgument(0))));
        }

        private HttpResponse<String> pick(HttpRequest sent) {
            String uri = sent.uri() == null ? "" : sent.uri().toString();
            for (java.util.Map.Entry<String, HttpResponse<String>> entry : bySuffix.entrySet()) {
                if (uri.endsWith(entry.getKey())) {
                    return entry.getValue();
                }
            }
            if (fallback != null) {
                return fallback;
            }
            // 夹具没准备这条路径：给一个一眼就能看出来的码，而不是悄悄复用别的响应
            return response(599, "{\"ok\":false,\"detail\":\"夹具没准备这条路径：" + uri + "\"}");
        }

        @SuppressWarnings("unchecked")
        Fixture() {
            when(client.getHttpClient()).thenReturn(http);
            when(http.newHttpRequestBuilder()).thenReturn(request);
            // 派生客户端回到同一个 mock：这里要断言的是"带没带零重试的标签"，不是有两套传输
            when(http.newBuilder()).thenReturn(derived);
            when(derived.tag(any())).thenReturn(derived);
            when(derived.build()).thenReturn(http);
            when(request.uri(anyString())).thenAnswer(invocation -> {
                lastUri[0] = invocation.getArgument(0);
                return request;
            });
            when(request.build()).thenAnswer(invocation -> {
                HttpRequest built = mock(HttpRequest.class);
                when(built.uri()).thenReturn(lastUri[0] == null ? null : URI.create(lastUri[0]));
                return built;
            });
            when(client.getMasterUrl()).thenReturn(url("https://127.0.0.1:6443"));
            when(client.pods()).thenReturn(pods);
            when(pods.inNamespace(anyString())).thenReturn(scoped);
            when(scoped.withName(anyString())).thenReturn(pod);
            when(scoped.resource(any())).thenReturn(pod);
            stubTransport();
        }

        /** 最近一次发出去的地址。 */
        String lastUri() {
            return lastUri[0];
        }
    }

    private static java.net.URL url(String value) {
        try {
            return URI.create(value).toURL();
        }
        catch (java.net.MalformedURLException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    /** 一条正常形状的 exec 响应。 */
    private static String execOk(String stdout, boolean truncated) {
        return "{\"exit_code\":0,\"stdout\":\"" + stdout + "\",\"stderr\":\"\",\"truncated\":" + truncated + "}";
    }

    @Test
    void exec打到pod_proxy路径并带上端口() {
        Fixture fixture = new Fixture();
        fixture.respond(200, execOk("42", false));
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        ExecResult result = gateway.exec(cluster(), handle(), "python3 -c 'print(6*7)'", 60L);

        ArgumentCaptor<String> uri = ArgumentCaptor.forClass(String.class);
        verify(fixture.request).uri(uri.capture());
        assertThat(uri.getValue())
            .endsWith("/api/v1/namespaces/palink-sandbox/pods/sbx-a3-s9:8000/proxy/exec");
        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("42");
    }

    @Test
    void 超时秒数同时写进入参JSON与HTTP等待() {
        Fixture fixture = new Fixture();
        fixture.respond(200, execOk("", false));
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        gateway.exec(cluster(), handle(), "sleep 1", 7L);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(fixture.request).post(org.mockito.ArgumentMatchers.eq("application/json"), body.capture());
        assertThat(body.getValue()).contains("\"timeout_seconds\":7");

        ArgumentCaptor<Long> wait = ArgumentCaptor.forClass(Long.class);
        verify(fixture.request).timeout(wait.capture(), org.mockito.ArgumentMatchers.eq(TimeUnit.SECONDS));
        // 等待 = 容器内超时 + 余量，且余量存在（不是相等）
        assertThat(wait.getValue()).isGreaterThan(7L).isLessThanOrEqualTo(17L);
    }

    /**
     * 复核的 Important 4：{@code timeoutSeconds} 不许原样传下去。agent 把 {@code <=0} 读成"没说"并补 60，
     * 于是传 0 就成了"容器 60 秒、HTTP 只等 10 秒"——正是上面那条测试的 Javadoc 禁止的倒挂。
     * 夹到 {@code [1, 600]} 之后两个数字都由同一个值推出来，极大值也不会把 {@code +10} 加成负数。
     */
    @Test
    void 容器侧超时夹到合法区间且两个数字同向() {
        Fixture fixture = new Fixture();
        fixture.respond(200, execOk("", false));
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        // 0 → 1 秒容器超时、11 秒等待（不是 60 与 10）
        gateway.exec(cluster(), handle(), "true", 0L);
        assertThat(capturedBody(fixture)).contains("\"timeout_seconds\":1");
        // 字面量，不是 MIN + SLACK 的引用：引用常量的写法在两个常量一起被改小时照样绿
        assertThat(capturedTimeout(fixture)).isEqualTo(11L);

        // 负数同样收到下限，不被 agent 读成"没说"
        gateway.exec(cluster(), handle(), "true", -30L);
        assertThat(capturedBody(fixture)).contains("\"timeout_seconds\":1");

        // 超过容器侧 MAX_TIMEOUT：本侧等待跟着封顶，不溢出
        gateway.exec(cluster(), handle(), "true", 900L);
        assertThat(capturedBody(fixture)).contains("\"timeout_seconds\":600");
        assertThat(capturedTimeout(fixture)).isEqualTo(610L);

        gateway.exec(cluster(), handle(), "true", Long.MAX_VALUE);
        assertThat(capturedTimeout(fixture)).isEqualTo(610L).isPositive();
    }

    /** 纯函数那一半：夹值的边界。 */
    @Test
    void 夹超时覆盖下界上限与中间值() {
        assertThat(Fabric8SandboxGateway.clampExecTimeout(0L))
            .isEqualTo(Fabric8SandboxGateway.MIN_EXEC_TIMEOUT_SECONDS);
        assertThat(Fabric8SandboxGateway.clampExecTimeout(Long.MIN_VALUE))
            .isEqualTo(Fabric8SandboxGateway.MIN_EXEC_TIMEOUT_SECONDS);
        assertThat(Fabric8SandboxGateway.clampExecTimeout(30L)).isEqualTo(30L);
        assertThat(Fabric8SandboxGateway.clampExecTimeout(Long.MAX_VALUE))
            .isEqualTo(Fabric8SandboxGateway.MAX_EXEC_TIMEOUT_SECONDS);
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
        assertThat(Fabric8SandboxGateway.absoluteUrl("https://127.0.0.1:6443", "/api/v1/x"))
            .isEqualTo("https://127.0.0.1:6443/api/v1/x");

        Fixture fixture = new Fixture();
        fixture.respond(200, execOk("", false));
        new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .exec(cluster(), handle(), "true", 5L);
        ArgumentCaptor<String> uri = ArgumentCaptor.forClass(String.class);
        verify(fixture.request).uri(uri.capture());
        assertThat(uri.getValue()).isEqualTo(
            "https://127.0.0.1:6443/api/v1/namespaces/palink-sandbox/pods/sbx-a3-s9:8000/proxy/exec");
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

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> gateway.exec(cluster(), handle(), "true", 5L), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown).hasMessageContaining("404");
        // 结构化：RBAC(403)、被驱逐(404)、连不上(-1) 三种处置方式不同的情况，调用方看字段不看字串
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.API_SERVER_STATUS);
        assertThat(thrown.httpStatus()).isEqualTo(404);
        assertThat(thrown.agentPath()).isEqualTo("/exec");
    }

    /** 连不上/读超时（README 的"没有 HTTP 语义"那一档）是沙箱级。 */
    @Test
    void 连不上算沙箱级() {
        Fixture fixture = new Fixture();
        when(fixture.http.sendAsync(any(HttpRequest.class), any(Class.class)))
            .thenReturn(CompletableFuture.failedFuture(new IOException("connection reset")));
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

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> gateway.waitReady(cluster(), handle(), 5L), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown).hasMessageContaining("node");
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.HEALTHZ_NOT_READY);
    }

    /** 反面对照：字段齐了才放行。少这条的话，上一条把健康也判死的写法照样绿。 */
    @Test
    void 运行时字段齐了才算就绪() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"python\":\"3.12.15\",\"node\":\"22.14.0\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties(), 1L);

        gateway.waitReady(cluster(), handle(), 5L);
        verify(fixture.pod).waitUntilReady(5L, TimeUnit.SECONDS);
        // Pod 身份与命名空间是按字面用的，不是 anyString()：换成写死的 sbx-000 也要能红
        verify(fixture.pods).inNamespace("palink-sandbox");
        verify(fixture.scoped).withName("sbx-a3-s9");
    }

    /**
     * 探针走的是 GET {@code /healthz}，且用的是那一档自己的等待秒数。
     *
     * <p>{@code respond(..)} 那种类"任何路径都答同一个"的夹具看不见这三件事：
     * 把 GET 写成 POST、把路径写成 {@code /readyz}、把等待并进 FILE_WAIT_SECONDS，全都照样绿。
     */
    @Test
    void healthz是GET且路径与等待秒数都按字面钉住() {
        Fixture fixture = new Fixture();
        fixture.respondTo("/proxy/healthz", 200, "{\"ok\":true,\"python\":\"3.12.15\",\"node\":\"22.14.0\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties(), 1L);

        gateway.waitReady(cluster(), handle(), 5L);

        assertThat(fixture.lastUri())
            .isEqualTo("https://127.0.0.1:6443/api/v1/namespaces/palink-sandbox/pods/sbx-a3-s9:8000/proxy/healthz");
        verify(fixture.request).uri(fixture.lastUri());
        // 字面 5 秒，不是 HEALTHZ_WAIT_SECONDS 的引用——引用常量的写法在常量被改掉时照样绿，
        // 那等于这三档等待秒数（探针 5 / 文件 30 / exec 超时+10）根本没被钉住
        verify(fixture.request).timeout(5L, TimeUnit.SECONDS);
        // GET 就是 GET：探针不许变成 POST（agent 的 do_POST 里没有 /healthz 那条路由，会变成 404）
        verify(fixture.request, never()).post(anyString(), anyString());
    }

    /** 文件那三次的等待秒数也按字面钉住（容器侧没有对应的超时入参，这一侧就是唯一的兜底）。 */
    @Test
    void 文件三次的HTTP等待用的是自己那一档() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"content\":\"\", \"truncated\":false}");
        new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .readFile(cluster(), handle(), "a.txt");
        verify(fixture.request).timeout(30L, TimeUnit.SECONDS);
        assertThat(fixture.lastUri()).endsWith("/proxy/files/read");
    }

    /**
     * 另外两条文件路径的字面形状也要像 read 那样钉住（复核 minor）：{@code respond(..)}
     * 那种"任何路径都答同一个"的夹具看不见写错的那一段（write 写成 writes、list 写成 ls 照样绿），
     * 而这类拼错在真集群上以 404 收场——看起来很像"沙箱没起来"。
     */
    @Test
    void 写入与列目录的字面路径各自钉住() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"entries\":[]}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        gateway.writeFile(cluster(), handle(), "a.txt", "x");
        verify(fixture.request).timeout(30L, TimeUnit.SECONDS);
        assertThat(fixture.lastUri()).endsWith("/proxy/files/write");

        gateway.listFiles(cluster(), handle(), ".");
        verify(fixture.request, times(2)).timeout(30L, TimeUnit.SECONDS);
        assertThat(fixture.lastUri()).endsWith("/proxy/files/list");
    }

    /**
     * 复核的 Important 6（收掉上一版遗留 §7.3.1）：ready 之后的收敛窗口按<b>墙上时间</b>走。
     * 上一版按轮数计，每轮还带 5 秒 HTTP 等待，15 轮最坏是 90 秒而不是 15 秒——
     * 而 {@code SandboxGateway} 把那个数叫"等待上限"，Task 13 的 STARTING 预算照它算。
     */
    @Test
    void healthz窗口按墙上时间封顶而不是按轮数() {
        Fixture fixture = new Fixture();
        fixture.respond(503, "{\"ok\":false,\"detail\":\"no\"}");
        long windowSeconds = 1L;
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties(), windowSeconds);

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> gateway.waitReady(cluster(), handle(), 5L))
            .isInstanceOf(SandboxUnavailableException.class);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        // 按轮数那一版是 15 轮 × (5 s + 1 s)；按截止时刻只有 窗口秒数 + 最后一轮
        assertThat(elapsedMillis).isLessThan(TimeUnit.SECONDS.toMillis(windowSeconds + 2L));
        // 1 秒窗口 = 第一轮 + 睡满 + 第二轮收尾；给一次余量是因为最后一轮的剩余时间可能还剩几毫秒
        verify(fixture.http, org.mockito.Mockito.atMost(4)).sendAsync(any(HttpRequest.class), any(Class.class));
        assertThat(elapsedMillis).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toMillis(windowSeconds) - 50L);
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
     * 复核的 Important 3：带集群名不是 {@code clientOf} 一处的事。
     * 执行面的沙箱级失败（5xx、连不上、信封不对）与 {@code waitReady} 那两条也要说清是哪个集群、
     * 哪个 Pod——RBAC 没配这一类的表现是"每个沙箱都起不来"，消息里那个名字是唯一线索。
     */
    @Test
    void 沙箱级消息一律带上集群与Pod身份() {
        Fixture fixture = new Fixture();
        fixture.respond(500, "{\"ok\":false,\"detail\":\"missing /bin/bash\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> gateway.exec(cluster(), handle(), "true", 5L), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown).hasMessageContaining("orbstack")
            .hasMessageContaining("palink-sandbox/sbx-a3-s9")
            .hasMessageContaining("/exec");
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.HTTP_ERROR);

        fixture.respond(503, "{\"ok\":false,\"detail\":\"agent 没起来\"}");
        // 窗口给 0：第一轮就不达标，当场出结论，测试不陪它等 15 秒
        SandboxUnavailableException notReady = catchThrowableOfType(
            () -> new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties(), 0L)
                .waitReady(cluster(), handle(), 5L), SandboxUnavailableException.class);
        assertThat(notReady).isNotNull();
        assertThat(notReady).hasMessageContaining("orbstack").hasMessageContaining("sbx-a3-s9");
    }

    /**
     * 复核的 Important 2：2xx 的解析也在档位之内。
     * 上一版 {@code JSONUtil.parseObj} 在 {@code post(..)} 外面跑，200 配一份 HTML 错误页
     * 逃出去的是 {@code JSONException}——两档都不是，Task 13 的 catch 接不住，Task 15 也没法喂回模型。
     */
    @Test
    void 状态2xx但不是JSON对象落沙箱级而不是JSONException() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "<html><body>502 Bad Gateway</body></html>");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> gateway.exec(cluster(), handle(), "true", 5L), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.BAD_ENVELOPE);
        assertThat(thrown).hasMessageContaining("不是 JSON 对象");
    }

    /** 同一条，形状是"合法的 JSON，但不是对象"：agent 从不回数组，回数组的不是 agent。 */
    @Test
    void 状态2xx但是JSON数组也落沙箱级() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "[]");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.listFiles(cluster(), handle(), "."))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("不是 JSON 对象");
    }

    /**
     * 200 配一份 K8s 的 {@code Status}：旧写法会解出 {@code exit_code=-1} 的"成功执行"，
     * 模型看见的是"命令跑了没输出"，Task 13 看见的是"这个沙箱健康"。
     * 现在的口径是沙箱级（{@code API_SERVER_STATUS}）——那压根不是 agent 答的话。
     */
    @Test
    void 状态2xx配K8s的Status不算一次成功执行() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"kind\":\"Status\",\"status\":\"Failure\",\"message\":"
            + "\"pods \\\"sbx-a3-s9\\\" not found\",\"reason\":\"NotFound\",\"code\":404}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> gateway.exec(cluster(), handle(), "true", 5L), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.API_SERVER_STATUS);
        assertThat(thrown).hasMessageContaining("not found").hasMessageContaining("不算一次成功执行");
    }

    /**
     * {@code exit_code} 的<b>类型</b>也要验（复核 minor）：旧写法 {@code json.getInt("exit_code", -1)}
     * 会静默降级——字符串 {@code "0"} 被 hutool 转成 0（"假成功"从另一扇门进来），
     * 字符串 {@code "abc"}、数组、null 一律变成 -1（模型看见"命令跑了，退出码 -1"）。
     * 形状不对就落 {@code BAD_ENVELOPE}，与 {@code entries} 里混进非对象同一条路。
     */
    @Test
    void exit_code形状不对时落沙箱级而不是静默变成零或负一() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"exit_code\":\"0\",\"stdout\":\"\",\"stderr\":\"\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> gateway.exec(cluster(), handle(), "true", 5L), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.BAD_ENVELOPE);
        assertThat(thrown).hasMessageContaining("exit_code");

        // 非数字字符串与数组：同一个"形状不对"档，不是 -1 的"成功结果"
        fixture.respond(200, "{\"exit_code\":\"abc\",\"stdout\":\"\",\"stderr\":\"\"}");
        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "true", 5L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("exit_code");
        fixture.respond(200, "{\"exit_code\":[1,2],\"stdout\":\"\",\"stderr\":\"\"}");
        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "true", 5L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("exit_code");

        // 反面对照：数字形状照常放行
        fixture.respond(200, "{\"exit_code\":3,\"stdout\":\"\",\"stderr\":\"\"}");
        assertThat(gateway.exec(cluster(), handle(), "true", 5L).exitCode()).isEqualTo(3);
    }

    /** 2xx 的形状对、但少了 {@code exit_code}：同样是"不能当成一次成功的结果"。 */
    @Test
    void 状态2xx少了exit_code也落沙箱级() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"stdout\":\"\",\"stderr\":\"\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "true", 5L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("exit_code");
    }

    /** {@code entries} 里混进非对象：上一版是裸 cast，逃出去的是 ClassCastException。 */
    @Test
    void listFiles条目不是对象时落沙箱级而不是ClassCastException() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"entries\":["
            + "{\"name\":\"a\",\"dir\":false,\"size\":1},\"不是对象\"],\"truncated\":false}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> gateway.listFiles(cluster(), handle(), "."), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.BAD_ENVELOPE);
        assertThat(thrown).hasMessageContaining("不是对象");
    }

    /** 连不上那一档的消息不许是 null：上一版 {@code new IOException(ex.getMessage(), ex)} 里
     *  {@code TimeoutException.getMessage()} 就是 null，失败消息长成"…：java.io.IOException"。 */
    @Test
    void 读超时说明白等了几秒且不取消就不算完() {
        CompletableFuture<HttpResponse<String>> pending = new CompletableFuture<>();
        assertThatThrownBy(() -> Fabric8SandboxGateway.await(pending, 0L, "POST", "/api/v1/x"))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("读超时 0 秒")
            .hasMessageContaining("/api/v1/x");
        // 我们已经宣布这一次不干了：不 cancel 的话库里的重试/读取还在后台往同一个容器里发
        assertThat(pending.isCancelled()).isTrue();
    }

    /** 消息为 null 的异常不能让失败消息跟着空掉。 */
    @Test
    void 没有消息的异常也要说得出是谁() {
        CompletableFuture<HttpResponse<String>> failed =
            CompletableFuture.failedFuture(new IOException((String) null));
        assertThatThrownBy(() -> Fabric8SandboxGateway.await(failed, 5L, "GET", "/healthz"))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("IOException")
            .hasMessageNotContaining("null");
    }

    /**
     * 复核的 Important 1：执行通道用的是<b>零重试</b>的派生客户端，一次 exec 就是<b>一次</b>传输，
     * 即使响应是 500。
     *
     * <p>fabric8 的 HTTP 层默认会把 429/5xx/IOException 的请求重发（默认 10 次），对 {@code /exec}
     * 就是"模型写的那条命令重跑最多 11 次"。这条断言管的是网关这一半：它必须把零重试的标签挂上去，
     * 并且自己不补第二次；标签到底能不能压住库里的重试，由 {@code AgentChannelRetryTest}
     * 用真 vertx 客户端加真本地服务器证。
     */
    @Test
    void agent回500时执行通道只发一次请求且带的是零重试标签() {
        Fixture fixture = new Fixture();
        fixture.respond(500, "{\"ok\":false,\"detail\":\"boom\"}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThatThrownBy(() -> gateway.exec(cluster(), handle(), "pip install foo", 5L))
            .isInstanceOf(SandboxUnavailableException.class);

        // 一次调用 = 一次传输：重试不在这一层，也不许在这一层自己补
        verify(fixture.http, times(1)).sendAsync(any(HttpRequest.class), any(Class.class));
        // 而且发出去的那条通道确实是被零重试标签武装过的
        ArgumentCaptor<Object> tag = ArgumentCaptor.forClass(Object.class);
        verify(fixture.derived).tag(tag.capture());
        assertThat(tag.getValue()).isInstanceOf(RequestConfig.class);
        assertThat(((RequestConfig) tag.getValue()).getRequestRetryBackoffLimit())
            .isEqualTo(Fabric8SandboxGateway.AGENT_HTTP_RETRY_LIMIT)
            .isZero();
        // 注意 -1 是"无限重试"，别被"关掉"的直觉写成 -1
        assertThat(((RequestConfig) tag.getValue()).getRequestRetryBackoffLimit())
            .isNotEqualTo(-1);
    }

    /** 打 agent 走派生通道，K8s 的 DSL 仍旧用父客户端：重试只关执行面那一半。 */
    @Test
    void 执行面走派生通道且一个集群只派生一次() {
        Fixture fixture = new Fixture();
        fixture.respond(200, execOk("ok", false));
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        gateway.exec(cluster(), handle(), "true", 5L);
        gateway.exec(cluster(), handle(), "true", 5L);

        // 派生一次就够：每 POST 一遍就 newBuilder() 会白造对象，缓存按基础 HttpClient 走
        verify(fixture.http, times(1)).newBuilder();
        verify(fixture.derived, times(1)).build();
        verify(fixture.http, times(2)).sendAsync(any(HttpRequest.class), any(Class.class));
    }

    /**
     * 复核的 Important 5：容器侧的 {@code truncated} 不许在 read/list 这一侧丢掉。
     * README 把它定为"这段是不是全文"的唯一权威，Task 15 要靠它分清"文件就这样"与"被截了"。
     */
    @Test
    void readFile把容器的truncated原样带出() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"content\":\"前一段\",\"size\":9,\"truncated\":true}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        SandboxGateway.FileContent read = gateway.readFile(cluster(), handle(), "big.txt");
        assertThat(read.content()).isEqualTo("前一段");
        assertThat(read.truncated()).isTrue();
    }

    /** 同一条的反面：没截过时不许报 true（否则模型永远以为文件只有一半）。 */
    @Test
    void readFile没截过时truncated是假() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"content\":\"全文\",\"size\":6,\"truncated\":false}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThat(gateway.readFile(cluster(), handle(), "a.txt").truncated()).isFalse();
    }

    /** {@code /files/list} 那一半：条目数撞上容器侧 2000 上限时这一位必须传出去。 */
    @Test
    void listFiles把条目的truncated带出且条目形状对() {
        Fixture fixture = new Fixture();
        fixture.respond(200, "{\"ok\":true,\"entries\":["
            + "{\"name\":\"probe.txt\",\"dir\":false,\"size\":27},"
            + "{\"name\":\"sub\",\"dir\":true,\"size\":0}],\"truncated\":true}");
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        SandboxGateway.FileListing listing = gateway.listFiles(cluster(), handle(), ".");
        assertThat(listing.truncated()).isTrue();
        assertThat(listing.entries()).containsExactly(
            new SandboxGateway.SandboxFileEntry("probe.txt", false, 27L),
            new SandboxGateway.SandboxFileEntry("sub", true, 0L));
    }

    /** 两档失败有共同父类：调用方只想知道"沙箱出事了"时 catch 一个就够。 */
    @Test
    void 两档失败可以一次catch接住() {
        Fixture unavailable = new Fixture();
        unavailable.respond(500, "{\"ok\":false,\"detail\":\"boom\"}");
        Fixture rejected = new Fixture();
        rejected.respond(400, "{\"ok\":false,\"detail\":\"path 越界\"}");

        assertThat(catchThrowableOfType(() -> new Fabric8SandboxGateway(c -> unavailable.client,
            new SandboxProperties()).exec(cluster(), handle(), "true", 5L),
            SandboxFailureException.class)).isInstanceOf(SandboxUnavailableException.class);
        assertThat(catchThrowableOfType(() -> new Fabric8SandboxGateway(c -> rejected.client,
            new SandboxProperties()).exec(cluster(), handle(), "true", 5L),
            SandboxFailureException.class)).isInstanceOf(SandboxInstructionException.class);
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
        verify(fixture.http, never()).sendAsync(any(HttpRequest.class), any(Class.class));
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
        verify(fixture.pods).inNamespace("palink-sandbox");
        verify(fixture.scoped).withName("sbx-a3-s9");
        verify(fixture.pod).tailingLines(7);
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
        verify(fixture.pod).tailingLines(60);
    }

    /** 对账用的那一半：Pod 在不在，读的是 get() 是否为空——而且读的就是那一个 Pod。 */
    @Test
    void podGone读的是get是否为空() {
        Fixture fixture = new Fixture();
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        assertThat(gateway.podGone(cluster(), handle())).isTrue();
        when(fixture.pod.get()).thenReturn(new io.fabric8.kubernetes.api.model.Pod());
        assertThat(gateway.podGone(cluster(), handle())).isFalse();
        // 两次查询都是同一个命名空间同一个 Pod（上一版这里也是 anyString()，等于什么都没钉）
        verify(fixture.pods, times(2)).inNamespace("palink-sandbox");
        verify(fixture.scoped, times(2)).withName("sbx-a3-s9");
    }

    /**
     * Ruling 46：存在性只是三条判据里的第一条。被节点驱逐与 {@code OOMKilled} 的 Pod 对象<b>仍然存在</b>
     * （phase 是 {@code Failed}），只按名字判"还在"就会把一个已经死掉的沙盒一直当成 RUNNING，
     * 而它占着 {@code uk_agent_active} 的额度；{@code Succeeded} 同理（跑完就退出的镜像也在这个形状里）。
     */
    @Test
    void podGone把Failed与Succeeded这两个终态phase算作没了() {
        assertThat(podGoneFor("Failed")).as("驱逐/OOMKilled：对象还在但里面已经死了").isTrue();
        assertThat(podGoneFor("Succeeded")).isTrue();
        assertThat(podGoneFor("Running")).isFalse();
        assertThat(podGoneFor("Pending")).as("还没调度完的沙盒不许被收成丢失").isFalse();
    }

    /**
     * Ruling 46 第二条：同名而不同 uid = 我们那一个 Pod 已经没了，站在名字上的是另一个对象。
     * 判成"还在"就等于让 Agent 继续往一个刚被重建过的容器里发命令（里面昨天装的依赖已经没了）。
     */
    @Test
    void podGone认出同名但uid不同的那个Pod() {
        Fixture fixture = new Fixture();
        when(fixture.pod.get()).thenReturn(podWithUidAndPhase("uid-另一个Pod", "Running"));

        assertThat(new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .podGone(cluster(), handle())).isTrue();
    }

    /** uid 对得上时不许顺手判丢失——那正是"还在跑的那一个"。 */
    @Test
    void podGone在uid对得上且phase还在时判定为还在() {
        Fixture fixture = new Fixture();
        when(fixture.pod.get()).thenReturn(podWithUidAndPhase("uid-1", "Running"));

        assertThat(new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .podGone(cluster(), handle())).isFalse();
    }

    /**
     * Ruling 46 的例外：{@code podUid} 是空串（老行、或 createPod 没交出 uid 的半成品行）时
     * 压根没有可比的身份，<b>跳过</b> uid 比较，只按存在性与 phase 判。
     * 拿空串去比 = 每一个这种行都判丢失，回收器就会把所有半成品沙盒收成 LOST。
     */
    @Test
    void podGone在podUid为空串时跳过uid比较() {
        Fixture fixture = new Fixture();
        when(fixture.pod.get()).thenReturn(podWithUidAndPhase("uid-别的", "Running"));
        SandboxHandle noUid = new SandboxHandle("palink-sandbox", "sbx-a3-s9", "");

        assertThat(new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .podGone(cluster(), noUid)).isFalse();
        // 同一条行把 phase 换成 Failed 仍然要判丢失（跳过比较不等于跳过对账）
        when(fixture.pod.get()).thenReturn(podWithUidAndPhase("uid-别的", "Failed"));
        assertThat(new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .podGone(cluster(), noUid)).isTrue();
    }

    /** 查到的对象缺 metadata/status（老服务端、被裁过列）时不许 NPE，也不许因此判丢失。 */
    @Test
    void podGone在metadata与status都缺时不判丢失() {
        Fixture fixture = new Fixture();
        when(fixture.pod.get()).thenReturn(new io.fabric8.kubernetes.api.model.Pod());

        assertThat(new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .podGone(cluster(), handle())).isFalse();
    }

    /** 按 phase 造一个同名同 uid 的 Pod，问一次 podGone。 */
    private static boolean podGoneFor(String phase) {
        Fixture fixture = new Fixture();
        when(fixture.pod.get()).thenReturn(podWithUidAndPhase("uid-1", phase));
        return new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .podGone(cluster(), handle());
    }

    private static io.fabric8.kubernetes.api.model.Pod podWithUidAndPhase(String uid, String phase) {
        return new io.fabric8.kubernetes.api.model.PodBuilder()
            .withNewMetadata().withUid(uid).endMetadata()
            .withNewStatus().withPhase(phase).endStatus()
            .build();
    }

    /** 建 Pod 用的是账本行（镜像/命名空间/Pod 名），UID 要带回来——没有它就对不了账。 */
    @Test
    void createPod用账本行建并把UID带回来() {
        Fixture fixture = new Fixture();
        when(fixture.pod.create()).thenReturn(new io.fabric8.kubernetes.api.model.PodBuilder()
            .withNewMetadata().withUid("uid-42").endMetadata().build());

        SandboxHandle handle = new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .createPod(cluster(), sandboxRow());

        ArgumentCaptor<io.fabric8.kubernetes.api.model.Pod> submitted =
            ArgumentCaptor.forClass(io.fabric8.kubernetes.api.model.Pod.class);
        verify(fixture.scoped).resource(submitted.capture());
        verify(fixture.pods).inNamespace("palink-sandbox");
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

        assertThat(new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .createPod(cluster(), sandboxRow()).podUid()).isEmpty();
    }

    /** 删 Pod 是幂等的：不存在不算错，也不许顺手把 IO 失败咽掉。 */
    @Test
    void deletePod删的是这个名字且不等删除结果() {
        Fixture fixture = new Fixture();
        new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
            .deletePod(cluster(), handle());
        // 上一版这里是 withName(anyString())：测试名字说"删的是这个名字"，断言却没验过那个名字
        verify(fixture.pods).inNamespace("palink-sandbox");
        verify(fixture.scoped).withName("sbx-a3-s9");
        verify(fixture.pod).delete();
    }

    /**
     * Pod 侧的 K8s 调用不许把 {@code KubernetesClientException} 裸逃出去：
     * Task 13 的 {@code finally} 与 Task 14 的回收循环 catch 的是沙箱失败，裸逃等于那一轮直接中断。
     */
    @Test
    void DSL抛的KubernetesClientException被包进档位() {
        Fixture deleteFixture = new Fixture();
        when(deleteFixture.pod.delete())
            .thenThrow(new KubernetesClientException("pods is forbidden", 403, null));
        assertPodApiFailure(() -> new Fabric8SandboxGateway(c -> deleteFixture.client, new SandboxProperties())
            .deletePod(cluster(), handle()));

        Fixture getFixture = new Fixture();
        when(getFixture.pod.get()).thenThrow(new KubernetesClientException("pods is forbidden", 403, null));
        assertPodApiFailure(() -> new Fabric8SandboxGateway(c -> getFixture.client, new SandboxProperties())
            .podGone(cluster(), handle()));

        Fixture createFixture = new Fixture();
        when(createFixture.pod.create())
            .thenThrow(new KubernetesClientException("pods is forbidden", 403, null));
        assertPodApiFailure(() -> new Fabric8SandboxGateway(c -> createFixture.client, new SandboxProperties())
            .createPod(cluster(), sandboxRow()));

        Fixture logFixture = new Fixture();
        io.fabric8.kubernetes.client.dsl.PrettyLoggable tailer =
            mock(io.fabric8.kubernetes.client.dsl.PrettyLoggable.class);
        when(logFixture.pod.tailingLines(3)).thenThrow(new KubernetesClientException("pods/log is forbidden", 403,
            null));
        // tailLogs 这一条不能抛：它在失败消息的拼装路径上，只能回一句话
        assertThat(new Fabric8SandboxGateway(c -> logFixture.client, new SandboxProperties())
            .tailLogs(cluster(), handle(), 3)).contains("取日志失败");
    }

    /** 三条 Pod 侧调用都要落进档位，且状态码是从异常字段来的。 */
    private static void assertPodApiFailure(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        SandboxUnavailableException thrown =
            catchThrowableOfType(call, SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.POD_API_FAILURE);
        assertThat(thrown.httpStatus()).isEqualTo(403);
        assertThat(thrown).hasMessageContaining("orbstack").hasMessageContaining("sbx-a3-s9");
    }

    /** 等就绪那一档：超时是 POD_NOT_READY，403 是 POD_API_FAILURE——两种处置人不一样。 */
    @Test
    void 等就绪的两种失败分得到档() {
        Fixture timeout = new Fixture();
        when(timeout.pod.waitUntilReady(any(long.class), any(TimeUnit.class)))
            .thenThrow(new KubernetesClientException("Wait timeout"));
        SandboxUnavailableException timedOut = catchThrowableOfType(
            () -> new Fabric8SandboxGateway(c -> timeout.client, new SandboxProperties())
                .waitReady(cluster(), handle(), 5L), SandboxUnavailableException.class);
        assertThat(timedOut).isNotNull();
        assertThat(timedOut.reason()).isEqualTo(SandboxFailureException.Reason.POD_NOT_READY);

        Fixture forbidden = new Fixture();
        when(forbidden.pod.waitUntilReady(any(long.class), any(TimeUnit.class)))
            .thenThrow(new KubernetesClientException("forbidden", 403, null));
        SandboxUnavailableException denied = catchThrowableOfType(
            () -> new Fabric8SandboxGateway(c -> forbidden.client, new SandboxProperties())
                .waitReady(cluster(), handle(), 5L), SandboxUnavailableException.class);
        assertThat(denied).isNotNull();
        assertThat(denied.reason()).isEqualTo(SandboxFailureException.Reason.POD_API_FAILURE);
        assertThat(denied.httpStatus()).isEqualTo(403);
    }

    /** 取日志失败不许把主异常盖掉：它在失败消息的拼装路径上。 */
    @Test
    void 取日志失败时只留一句话不抛第二次() {
        Fixture fixture = new Fixture();
        when(fixture.pod.tailingLines(60)).thenThrow(new KubernetesClientException("日志也拿不到"));
        when(fixture.pod.waitUntilReady(any(long.class), any(TimeUnit.class)))
            .thenThrow(new KubernetesClientException("Wait timeout"));

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> new Fabric8SandboxGateway(cluster -> fixture.client, new SandboxProperties())
                .waitReady(cluster(), handle(), 5L), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown).hasMessageContaining("取日志失败").hasMessageContaining("Wait timeout");
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.POD_NOT_READY);
    }

    /**
     * 复核 M3：{@code ；日志尾部=} 是<b>跨模块契约</b>，不是这句中文的措辞问题。
     * 生命周期把它前面那句话原样落进 {@code cue_sandbox.stop_reason}（VARCHAR(512)，并按尾部截断，
     * 见 {@code SandboxLifecycle} 的 {@code keepTail}），Task 15 与运维都照这个标记去取日志那一段；
     * 而 {@code tailLogs} 这一层不会被再调一次（同一段塞两遍就挤不进列了）。
     * 两条 {@code waitReady} 失败消息都要自带这个标记——改了措辞、或只在其中一条里有，这里就红。
     */
    @Test
    void waitReady的两条失败消息都带上日志尾部标记() {
        Fixture ready = new Fixture();
        when(ready.pod.waitUntilReady(any(long.class), any(TimeUnit.class)))
            .thenThrow(new KubernetesClientException("Wait timeout"));
        stubLogTail(ready, "ImagePullBackOff: 镜像拉不下来");
        SandboxUnavailableException notReady = catchThrowableOfType(
            () -> new Fabric8SandboxGateway(c -> ready.client, new SandboxProperties())
                .waitReady(cluster(), handle(), 5L), SandboxUnavailableException.class);
        assertThat(notReady).isNotNull();
        assertThat(notReady.getMessage()).endsWith("；日志尾部=ImagePullBackOff: 镜像拉不下来");

        // 第二档：Pod ready 了但 /healthz 不达标。窗口给 0，第一轮就出结论，测试不陪它等 15 秒
        Fixture healthz = new Fixture();
        healthz.respond(503, "{\"ok\":false,\"detail\":\"agent 没起来\"}");
        stubLogTail(healthz, "ModuleNotFoundError: No module named 'agent'");
        SandboxUnavailableException probed = catchThrowableOfType(
            () -> new Fabric8SandboxGateway(c -> healthz.client, new SandboxProperties(), 0L)
                .waitReady(cluster(), handle(), 5L), SandboxUnavailableException.class);
        assertThat(probed).isNotNull();
        assertThat(probed.getMessage()).endsWith("；日志尾部=ModuleNotFoundError: No module named 'agent'");
    }

    /** 让 {@code pods().inNamespace(..).withName(..).tailingLines(60).getLog()} 交出这一行日志。 */
    private static void stubLogTail(Fixture fixture, String log) {
        io.fabric8.kubernetes.client.dsl.PrettyLoggable tailer =
            mock(io.fabric8.kubernetes.client.dsl.PrettyLoggable.class);
        when(fixture.pod.tailingLines(Fabric8SandboxGateway.LOG_TAIL_LINES)).thenReturn(tailer);
        when(tailer.getLog()).thenReturn(log);
    }

    /**
     * 已经在两档之内的异常不许被二次包装：masterUrl/执行通道拿不到时是 {@code CLIENT_UNAVAILABLE}，
     * 让 {@code post(..)} 的 transport 分支再包一层就变成"连不上"——那是给运维的另一句结论。
     */
    @Test
    void 已经成档的失败不再被包一层() {
        Fixture fixture = new Fixture();
        when(fixture.client.getMasterUrl()).thenReturn(null);
        Fabric8SandboxGateway gateway = new Fabric8SandboxGateway(
            cluster -> fixture.client, new SandboxProperties());

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> gateway.exec(cluster(), handle(), "true", 5L), SandboxUnavailableException.class);
        assertThat(thrown).isNotNull();
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.CLIENT_UNAVAILABLE);
        assertThat(thrown).hasMessageContaining("masterUrl");
        verify(fixture.http, never()).sendAsync(any(HttpRequest.class), any(Class.class));
    }

    private static Sandbox sandboxRow() {
        Sandbox row = new Sandbox();
        row.setAgentId(3L);
        row.setNamespace("palink-sandbox");
        row.setPodName("sbx-a3-s9");
        row.setImage("palink-sandbox-dev:local");
        row.setCpuMillis(1000);
        row.setMemoryMb(1024);
        return row;
    }

    /** 最近一次发出去的请求体（builder 是同一个 mock，取最后一次 post 的实参）。 */
    private static String capturedBody(Fixture fixture) {
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(fixture.request, org.mockito.Mockito.atLeastOnce())
            .post(org.mockito.ArgumentMatchers.eq("application/json"), body.capture());
        return body.getValue();
    }

    /** 最近一次设的 HTTP 等待秒数。 */
    private static long capturedTimeout(Fixture fixture) {
        ArgumentCaptor<Long> wait = ArgumentCaptor.forClass(Long.class);
        verify(fixture.request, org.mockito.Mockito.atLeastOnce())
            .timeout(wait.capture(), org.mockito.ArgumentMatchers.eq(TimeUnit.SECONDS));
        return wait.getValue();
    }
}
