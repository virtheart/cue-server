package com.virtheart.palink.core.sandbox;

import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.RequestConfig;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.vertx.VertxHttpClientFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 复核的 Important 1 的另一半：零重试那个标签<b>真的</b>能压住 fabric8 的重发。
 *
 * <p>{@code Fabric8SandboxGatewayTest} 里那条"一次 exec 只有一次 sendAsync"管的是网关这一侧——
 * mocked 的 HttpClient 看不见库里的重试循环，所以那条断言证不了"标签有效"。这一类不 mock 传输：
 * 它用<b>真的</b> vertx 客户端（与被测代码同一个 7.8.0、同一条 {@code StandardHttpClient.sendAsync →
 * SendAsyncUtils → retryWithExponentialBackoff} 链）打一个<b>真的</b>本地服务器，服务器按收到的
 * 请求次数记账。标签取自被测代码自己的
 * {@link Fabric8SandboxGateway#agentChannelRetryConfig(io.fabric8.kubernetes.client.KubernetesClient)}，
 * 所以这里跑的正是生产要挂上去的那一份。
 *
 * <p>两条对照：
 * <ol>
 *   <li>零重试标签 + agent 回 500 → 服务器只收到 <b>1</b> 次。这是"模型写的那条命令不会被重跑"的根据。</li>
 *   <li>同一个服务器、限 3 次重试且退避 1 毫秒 → 收到 <b>4</b> 次。这一条是计数器自己的对照：
 *       它证明第 1 条的 1 是"真的没重发"，不是"计数器数不到"。</li>
 * </ol>
 * 默认那份（10 次、起始 100 ms）等价于第 2 条的形状，只是要等 6 秒才跑完，所以这里用 3 次代表它——
 * 旋钮是同一个（{@code requestRetryBackoffLimit}），值换不换不影响结论。
 */
class AgentChannelRetryTest {

    private HttpServer server;

    private final AtomicInteger hits = new AtomicInteger();

    private final List<HttpClient> opened = new ArrayList<>();

    @BeforeEach
    void startFailingAgent() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 每次都回 500：这正是 shouldRetry 里 code >= 500 那一支，也是 /exec 上最危险的一支
        server.createContext("/exec", exchange -> {
            hits.incrementAndGet();
            byte[] body = "{\"ok\":false,\"detail\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void teardown() {
        for (HttpClient client : opened) {
            client.close();
        }
        opened.clear();
        server.stop(0);
    }

    @Test
    void 零重试标签让同一个500只发一次而放开限制就是一次接一次() throws Exception {
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/exec";

        // 第 1 条：生产要挂的那份标签（由被测代码自己算出来）
        int limitZero = Fabric8SandboxGateway.agentChannelRetryConfig(null).getRequestRetryBackoffLimit();
        assertThat(limitZero).as("网关那份标签的重试次数").isZero();
        int code = sendOnce(channel(Fabric8SandboxGateway.agentChannelRetryConfig(null)), url);
        assertThat(code).isEqualTo(500);
        assertThat(hits.get()).as("agent 回 500 时服务器实际收到的 POST 次数").isEqualTo(1);

        // 第 2 条：计数器的对照——同一个服务器、同一个旋钮，限制一开就数得到重发
        hits.set(0);
        RequestConfig threeRetries = new RequestConfigBuilder()
            .withRequestRetryBackoffLimit(3)
            .withRequestRetryBackoffInterval(1)   // 毫秒，别在测试里真等指数退避
            .build();
        assertThat(sendOnce(channel(threeRetries), url)).isEqualTo(500);
        assertThat(hits.get()).as("限 3 次重试 = 首次 + 3 次重发").isEqualTo(4);
    }

    /**
     * 标签只改重试那一件事：{@code RequestConfig} 上其余字段（impersonation、requestTimeout…）
     * 是整个覆盖成默认值就等于悄悄改了语义，所以这里从一份带值的配置出发，两头都要断言。
     */
    @Test
    void 派生标签只改重试次数其余沿用该集群客户端的配置() {
        RequestConfig base = new RequestConfigBuilder()
            .withImpersonateUsername("sandbox-runner")
            .withRequestRetryBackoffLimit(7)
            .withRequestTimeout(1234)
            .build();
        // Config 的 requestConfig 没有 setter（那一份是构造函数里 new 出来的），所以给一个 mock Config：
        // 被测代码读的就是 getRequestConfig() 这一个口子，绕开本机 kubeconfig 也让断言只盯着标签本身。
        Config config = mock(Config.class);
        when(config.getRequestConfig()).thenReturn(base);
        KubernetesClient client = mock(KubernetesClient.class);
        when(client.getConfiguration()).thenReturn(config);

        RequestConfig derived = Fabric8SandboxGateway.agentChannelRetryConfig(client);

        assertThat(derived.getRequestRetryBackoffLimit()).isZero();
        assertThat(derived.getImpersonateUsername()).isEqualTo("sandbox-runner");
        assertThat(derived.getRequestTimeout()).isEqualTo(1234);
    }

    /** 拿不到 Config（测试给的 mock、或客户端没配）时不许炸，退回 fabric8 的默认值再改重试。 */
    @Test
    void 拿不到配置时也给出可用的零重试标签() {
        assertThat(Fabric8SandboxGateway.agentChannelRetryConfig(null)
            .getRequestRetryBackoffLimit()).isZero();
        KubernetesClient bare = mock(KubernetesClient.class);   // getConfiguration() 返回 null
        assertThat(Fabric8SandboxGateway.agentChannelRetryConfig(bare)
            .getRequestRetryBackoffLimit()).isZero();
    }

    /**
     * 与库里的判据对齐：0 是"永不重试"，<b>-1 是"无限重试"</b>。
     * 这条不测就没人知道为什么常量写 0 而不是 -1（{@code shouldRetry} 的直觉是"负数=关掉"，这里不成立）。
     */
    @Test
    void 零是永不重试而负一是无限() {
        assertThat(io.fabric8.kubernetes.client.utils.ExponentialBackoffIntervalCalculator
            .from(Fabric8SandboxGateway.agentChannelRetryConfig(null)).shouldRetry()).isFalse();
        RequestConfig unlimited = new RequestConfigBuilder()
            .withRequestRetryBackoffLimit(io.fabric8.kubernetes.client.utils
                .ExponentialBackoffIntervalCalculator.UNLIMITED_RETRIES).build();
        assertThat(io.fabric8.kubernetes.client.utils.ExponentialBackoffIntervalCalculator
            .from(unlimited).shouldRetry()).isTrue();
        // fabric8 自己的默认值是 10 次：不改标签就是"最多跑 11 遍"
        assertThat(new RequestConfigBuilder().build().getRequestRetryBackoffLimit()).isEqualTo(10);
    }

    /** 造一个挂了指定标签的真 vertx 客户端（与被测代码同一套 HTTP 层）。 */
    private HttpClient channel(RequestConfig requestConfig) {
        HttpClient client = new VertxHttpClientFactory().newBuilder().tag(requestConfig).build();
        opened.add(client);
        return client;
    }

    /** 发一次 {@code /exec} 的 POST，返回状态码——一次调用，本层不补第二次。 */
    private int sendOnce(HttpClient client, String url) throws Exception {
        HttpRequest request = client.newHttpRequestBuilder()
            .uri(url)
            .timeout(20L, TimeUnit.SECONDS)
            .post("application/json", "{\"command\":\"echo hi\",\"timeout_seconds\":5}")
            .build();
        HttpResponse<String> response = client.sendAsync(request, String.class).get(20L, TimeUnit.SECONDS);
        return response.code();
    }
}
