package com.virtheart.palink.core.sandbox;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.virtheart.palink.core.k8s.K8sClientFactory;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.RequestConfig;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 走 fabric8 + API Server 的 pod proxy。
 *
 * <p>两个刻意选择：
 * <ol>
 *   <li>执行面用容器内的极简 HTTP agent，而不是 fabric8 的 {@code pods().exec()} 流式通道：
 *       传代码、限时、截断 stdout、拿退出码这些语义用 exec 做很别扭，换成非 K8s 运行时还要重写整层
 *       （spec §3.3）。</li>
 *   <li>访问 agent 走 {@code /api/v1/namespaces/{ns}/pods/{name}:{port}/proxy/...}，
 *       而不是直连 Pod IP，也不用 port-forward。理由有三条，第一条在本机被实测推翻了，剩下两条才是真的：
 *       <ul>
 *         <li><b>计划说"Pod 网段从 macOS 宿主不可路由"——OrbStack 上这句不成立</b>：实测
 *             {@code curl http://192.168.194.10:8000/healthz} 从宿主直连 Pod IP 返回 200
 *             （OrbStack 把 VM 的网络透传出来了）。真按 Pod IP 直连的话，代码就只在"这个集群的宿主恰好能路由
 *             Pod CIDR"时能用——换任何一个 API Server 在远端的集群就整片失效，而 proxy 路径两边一样。</li>
 *         <li>凭据只用一份（客户端的 {@code Config}）：不用另管一份 kubeconfig 解析，也不用给每个 Pod 的
 *             8000 端口开 Service/Ingress。</li>
 *         <li>{@code agent.py} 的 {@code /exec} 在 {@code 0.0.0.0:8000} 上<b>没有鉴权</b>（README
 *             "暴露面"一节）。直连 Pod IP 等于把"任何能路由到 Pod 网段的东西都能以 uid 1000 执行命令"
 *             这条路打开；走 proxy 至少要持有集群凭据，并且能被 NetworkPolicy 收在 API Server 一侧。</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * <p><b>执行通道一次就是只有一次（零重试）</b>：fabric8 的 HTTP 层默认会替我们把请求重发。
 * 对着 7.8.0 的源码确认过这条链：{@code sendAsync(req, String.class)} →
 * {@code HttpResponse.SupportedResponses.STRING} → {@code SendAsyncUtils.string/bytes} →
 * {@code StandardHttpClient.consumeBytes} → {@code retryWithExponentialBackoff}，而它的
 * {@code shouldRetry} 命中条件是 <b>429、{@code code >= 500}、以及任何 IOException</b>，
 * 参数取自客户端上的 {@link RequestConfig} 标签（默认 10 次、起始 100 ms 指数退避）。
 * 对 K8s 的 GET/watch 这是对的，对 {@code /exec} 是错的：agent 回一个 500，
 * 模型写的那条命令就会被重跑最多 11 次（{@code rm -rf}、{@code pip install}、写文件都不幂等）；
 * 一次 {@code send()} 读超时之后，若我们已经宣布"这个沙箱没了"，后台那个重试循环还在往同一个容器里发。
 * 所以打 agent 的那条通道是从集群客户端 {@code newBuilder()} 派生出来的<b>零重试</b>客户端
 * （{@link #agentChannel}），K8s 的 DSL 仍旧用父客户端、重试不动。派生是廉价的——
 * {@code copy(client)} 之后 {@code build()} 复用父客户端的 Vert.x 连接池与全部拦截器
 * （凭据、impersonation、token 刷新都在拦截器那一侧，与这里换的标签无关），只换一个标签；
 * 执行通道按基础 HttpClient 缓存在 {@link #agentChannels} 里，<b>那张 WeakHashMap 不会自清</b>——
 * 派生的客户端强引用着它的基础键，条目只在整张 map 被丢掉或清空时才消失，集群每换代一次多留一条
 * （增长以客户端世代数为界）。
 * 重试次数取 0 而不是"关掉某个开关"：{@code ExponentialBackoffIntervalCalculator.shouldRetry}
 * 的判据是 {@code maxRetries < 0 || attempt < maxRetries}，0 走第二个分支即"永不重试"，
 * <b>而 -1 是"无限重试"</b>——这一条由 {@code AgentChannelRetryTest} 用真 vertx 客户端加真本地服务器钉住
 * （同一个 500：零重试那份收到 1 次请求，限 3 次那份收到 4 次）。超时那一路还会 {@code future.cancel(true)}：
 * 取消的就是在飞的那一个 future（撤回不了已经在线路上的那一次）——重试上限已经是 0，
 * 本就没有"下一轮"可以让它去阻止。
 *
 * <p><b>凭据这件事已经现场证实（本计划唯一的未知项，2026-10-08 在 orbstack 上跑的 Step 5 探针，
 * 探针 Pod 一律叫 {@code sbx-probe-*}，跑完连命名空间一起删）</b>：
 * {@code client.getHttpClient()} 建的请求<b>对任意路径都自带集群凭据</b>，不需要显式加
 * {@code Authorization} 头，也不需要退回 {@code exec()} / port-forward。四条实测：
 * <pre>
 * 无凭据客户端        GET .../pods/sbx-probe-1:8000/proxy/healthz -> 401 Unauthorized
 * kubeconfig 客户端证书 同一条路径                               -> 200 {"ok": true, "python": "3.12.15", "node": "22.14.0"}
 * 仅 bearer token 的客户端 同一条路径（SA sbx-probe-sa 无 pods/proxy 权限）
 *                  -> 403 'pods "sbx-probe-1:8000" is forbidden: User
 *                          "system:serviceaccount:palink-sandbox:sbx-probe-sa"
 *                          cannot get resource "pods/proxy"'
 * 无凭据 + 手工加 Authorization 头                              -> 403（同上）
 * </pre>
 * 第三条是判决性的：请求对象上的头实测一个都没有（{@code HttpRequest.headers()} 返回空表），
 * API Server 却把调用者认成了
 * 那个 ServiceAccount——token 是 fabric8 在客户端层面加的，与路径无关。第一条走的是 TLS 层
 * （kubeconfig 里的客户端证书在握手里交出去，请求对象上一个头都没有，照样 200），同理与路径无关。
 * 另一侧的对照也过：{@code kubectl get --raw} 同一条路径返回同一个 200 响应体。
 * 零重试那份派生客户端继承同一套拦截器，凭据形状与上面四条一致（Task 16 复现时记得负对照要关掉
 * autoConfigure）。
 *
 * <p>同一个探针还把本类的四个方法在真集群上走了一遍（Pod 由 {@link PodSpecFactory} 生成、
 * 名字 {@code sbx-probe-2}）：{@code createPod} 拿到 uid、{@code waitReady} 过关、
 * {@code exec} 返回 {@code exitCode=0 / stdout="palink-42"}、{@code readFile} 读一个不存在的文件
 * 抛的是 {@link SandboxInstructionException}（status=400、retryable=false）而不是"沙箱没了"。
 * API Server 存下来的那份规格也 Side-witness 过：{@code automountServiceAccountToken=false}
 * （容器里 {@code /var/run/secrets/kubernetes.io/serviceaccount/token} 确实不存在）、
 * {@code runAsNonRoot=true/uid 1000}、{@code ephemeral-storage} 2Gi 双向、{@code activeDeadlineSeconds=1800}、
 * {@code terminationGracePeriodSeconds=0}、无 nodeSelector/affinity。
 *
 * <p><b>探针同时挣到一条与凭据无关但必须改计划的实测</b>：{@code newHttpRequestBuilder().uri(String)}
 * 在 fabric8 7.8.0 的 Vert.x 后端<b>不认相对路径</b>， {@code /api/v1/...} 会在 {@code sendAsync} 里以
 * {@code java.net.MalformedURLException: no protocol} 抛出（mock 出来的 HttpClient 看不见这件事）。
 * 所以 {@link #send} 先把 proxy 路径按 {@link #absoluteUrl} 拼到 {@code client.getMasterUrl()} 上，
 * 路径形状本身仍由 {@link #proxyPath} 单独成函数、单独钉。
 *
 * <p>失败分两档（{@code deploy/sandbox/README.md} 的错误表就是这两档），共同父类是
 * {@link SandboxFailureException}（调用方只想知道"沙箱出事了"时 catch 那一个就够）：
 * <ul>
 *   <li>{@link SandboxInstructionException} = agent 明确回了 4xx 且响应体是 agent 的形状
 *       （这条指令的问题）。</li>
 *   <li>{@link SandboxUnavailableException} = 5xx、连不上、超上限、Pod 侧的 K8s 调用失败，
 *       以及 API Server 自己回的话（{@code {"kind":"Status",…}}：Pod 不在 / 凭据不对 /
 *       RBAC 不给 {@code pods/proxy}）。
 *       <b>2xx 也在这套校验之内</b>（{@link #post} 返回的就是校验过的对象）：200 而 body 不是 JSON 对象、
 *       是 HTML、是数组、是 K8s 的 Status、少了这一条路径本该有的键、{@code entries} 里混了非对象，
 *       或者 {@code exit_code} 不是数字（字符串 {@code "0"} 不许被静默转成一次"成功执行"）——
 *       一律沙箱级，不会以 {@code JSONException}／{@code ClassCastException} 逃出这两档。
 *       特别地，<b>200 + {@code kind:"Status"} 不算一次成功的执行</b>：那是 API Server 或中间某层
 *       替 Pod 答的话，沿旧写法它会变成 {@code exit_code=-1} 的"成功结果"——模型看见的是
 *       "命令跑了，没输出"，Task 13 看见的是"这个沙箱健康"，两边都被骗。</li>
 * </ul>
 * 每一档都带结构化的 {@link SandboxFailureException.Reason} 与 {@code httpStatus()}，
 * 这样"RBAC 没配（403）"、"Pod 被驱逐（404）"、"连接被重置（无状态码）"三种处置方式不同的情况，
 * 在调用方那边是判断字段而不是匹配消息字串。沙箱级的消息一律带集群与 Pod 的身份，并由
 * {@link #sandboxFailure} 记<b>一次</b>日志：多集群是常态，不写名字运维只能挨个试
 * （口径与 {@code ClusterPool} 的降级日志一致），而 RBAC 没配这一类的表现是"每个沙箱都起不来"，
 * 日志里那个集群名就是唯一线索。
 */
@Slf4j
@Component
public class Fabric8SandboxGateway implements SandboxGateway {

    /** HTTP 等待相对容器侧超时的余量：让容器先收尾，客户端再断开。 */
    static final long TIMEOUT_SLACK_SECONDS = 10L;

    /** healthz 不通时取多少行日志进 stop_reason。 */
    static final int LOG_TAIL_LINES = 60;

    /** 单次 /healthz 的 HTTP 等待秒数（探针用，短一点，窗口在 {@code waitReady} 那边）。 */
    static final long HEALTHZ_WAIT_SECONDS = 5L;

    /** Pod ready 之后再给 agent 的运行时字段多少秒收敛窗口（墙上时间，按截止时刻轮询）。 */
    static final long HEALTHZ_WINDOW_SECONDS = 15L;

    /** 收敛窗口内两次 /healthz 之间的间隔。 */
    private static final long HEALTHZ_POLL_INTERVAL_MS = 1_000L;

    /** 文件三次的 HTTP 等待秒数（容器侧没有对应的超时，纯粹是本侧的兜底）。 */
    static final long FILE_WAIT_SECONDS = 30L;

    /**
     * 容器侧超时的下限。0 或负数<b>不许</b>原样传下去：{@code agent.py} 把 {@code <=0} 读成"没说"
     * 并补 60，而本侧 HTTP 等待是 {@code timeout + 10}，于是传 0 就成了"容器跑 60 秒、客户端只等 10 秒"
     * ——正是这一层最不该出现的倒挂（容器里还在跑、客户端先断开，下一次执行撞上还没结束的进程）。
     * 夹过之后两个数字都由同一个值推出来。
     */
    static final long MIN_EXEC_TIMEOUT_SECONDS = 1L;

    /**
     * 容器侧超时的上限，就是 {@code agent.py} 的 {@code MAX_TIMEOUT}：更大的数容器不会照做，
     * 本侧等待还会跟着溢出（{@code Long.MAX_VALUE + 10} 直接翻成负数）。
     */
    static final long MAX_EXEC_TIMEOUT_SECONDS = 600L;

    /**
     * 执行通道的重试次数。0 = 永不重试（{@code ExponentialBackoffIntervalCalculator.shouldRetry}
     * 走 {@code attempt < 0} 那一支）；<b>不要</b>顺手改成 -1，那是"无限重试"。
     */
    static final int AGENT_HTTP_RETRY_LIMIT = 0;

    /**
     * 请求体上限。agent 侧只保证<b>字段值</b> ≤ 64 KiB，且 {@code /files/write} 的入参根本没有上限
     * （README 把"再限一层"划给本任务）：一次 100 MiB 的写入挤爆的是 Pod 的 2 Gi 临时存储，
     * 而模型一次工具调用本来也产不出那么多文本。超了就地拒绝——不占线路也不进 Pod。
     */
    private static final int MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024;

    /**
     * 响应体上限。按 README 的口径，两个 64 KiB 字段被 {@code ensure_ascii} 顶到约两倍也只有 ~256 KiB，
     * 再大就说明镜像里的截断口径和这份代码不是同一版本（旧镜像按码点截过：实测 393 KiB），
     * 那属于"沙箱不是我以为的那个沙箱"，按沙箱级失败处理而不是悄悄吃掉。
     *
     * <p>它是<b>探测器不是限流器</b>：{@code sendAsync(request, String.class)} 已经把整个响应体
     * 缓冲成 String 才轮到这一层数字节。所以"先按 Content-Length 拦一道"那种改法并不省内存
     * （真要在物化之前拦得换 {@code InputStream} 分支，那是另一件事），只是把同一句结论说得更早，
     * 因此不加。
     */
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;

    /** agent 忙时的机器可读位（{@code agent.py} 的 {@code code} 字段）。 */
    private static final String BUSY_CODE = "busy";

    /** 老镜像没有 {@code code} 字段时的退路：按 detail 字串认。 */
    private static final String BUSY_DETAIL = "sandbox busy";

    /** K8s 状态对象那个 {@code kind}：认它就能把"API Server 答的"和"agent 答的"分开。 */
    private static final String STATUS_KIND = "Status";

    /**
     * Pod 的两个终态 phase（{@link #podGone} 的第③条判据）。
     *
     * <p>用字符串而不是枚举：K8s 的 phase 本来就是开放字串（服务端加值不破坏客户端），
     * 而 fabric8 7.8 没有给 Pod 的 phase 提供枚举常量。
     */
    private static final String PHASE_FAILED = "Failed";

    /** 跑完就退出的那个终态 phase：容器不会一直在，账上也不该一直在。 */
    private static final String PHASE_SUCCEEDED = "Succeeded";

    private final ClusterClient clients;

    private final SandboxProperties properties;

    /** ready 之后的运行时收敛窗口；三参构造是给测试留的口子，生产用默认值。 */
    private final long healthzWindowSeconds;

    /**
     * 零重试的执行通道，按基础 HttpClient 缓存。
     *
     * <p>{@code K8sClientFactory} 按 {@code conn_code + update_time} 换客户端并关掉旧的，这张 map 因此用
     * {@code WeakHashMap}——但<b>别把它读成"会自清"</b>：派生的客户端强引用着它的基础键，
     * 条目只在整张 map 被丢掉或清空时才消失；集群每换代一次多留一条，增长以客户端世代数为界
     * （换代本来就少，这点滞留不成问题，别当缓存泄漏去改结构）。
     * 派生客户端与父客户端共享连接池和 closed 标志，本类不 close 它（父客户端关掉时它一起关掉）。
     */
    private final Map<HttpClient, HttpClient> agentChannels =
        Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * 唯一的 Spring 入口。
     *
     * <p>{@code @Autowired} 不是可有可无的：本类有三个构造器，Spring 在多构造器且都没标注时
     * 回退找无参构造器，实测（boot 4.1.1，bare suite）会以 "No default constructor found"
     * 让 {@code PalinkApplicationTests.contextLoads} 红——与 {@code K8sClientFactory} 当初踩过的是同一个坑。
     */
    @Autowired
    public Fabric8SandboxGateway(K8sClientFactory factory, SandboxProperties properties) {
        this(factory::clientFor, properties, HEALTHZ_WINDOW_SECONDS);
    }

    /** 测试构造：把"集群 → 客户端"换成假实现。 */
    Fabric8SandboxGateway(ClusterClient clients, SandboxProperties properties) {
        this(clients, properties, HEALTHZ_WINDOW_SECONDS);
    }

    /**
     * 测试构造。
     *
     * @param clients              集群到客户端的口子
     * @param properties           端口与截断上限
     * @param healthzWindowSeconds ready 之后等运行时字段出现的窗口，<b>墙上秒数</b>（生产别传小的）
     */
    Fabric8SandboxGateway(ClusterClient clients, SandboxProperties properties, long healthzWindowSeconds) {
        this.clients = clients;
        this.properties = properties;
        this.healthzWindowSeconds = healthzWindowSeconds;
    }

    /** 集群到客户端的口子。 */
    @FunctionalInterface
    interface ClusterClient {
        KubernetesClient of(K8sCluster cluster);
    }

    @Override
    public SandboxHandle createPod(K8sCluster cluster, Sandbox sandbox) {
        KubernetesClient client = clientOf(cluster);
        Pod pod = PodSpecFactory.devPod(sandbox, properties);
        String namespace = sandbox.getNamespace();
        String podName = sandbox.getPodName();
        Pod created = podCall(cluster, namespace, podName, "创建 Pod",
            () -> client.pods().inNamespace(namespace).resource(pod).create());
        String uid = created.getMetadata() == null ? "" : created.getMetadata().getUid();
        return new SandboxHandle(namespace, podName, uid == null ? "" : uid);
    }

    @Override
    public void waitReady(K8sCluster cluster, SandboxHandle handle, long timeoutSeconds) {
        KubernetesClient client = clientOf(cluster);
        try {
            client.pods().inNamespace(handle.namespace()).withName(handle.podName())
                .waitUntilReady(timeoutSeconds, TimeUnit.SECONDS);
        }
        catch (RuntimeException ex) {
            throw sandboxFailure(cluster, handle, null, readyFailureReason(ex), httpStatusOf(ex),
                "等待就绪失败（上限 " + timeoutSeconds + " 秒）：" + describe(ex)
                    + "；日志尾部=" + tailQuiet(client, handle, LOG_TAIL_LINES), ex);
        }
        // ready 只代表探针/容器状态过关，而 /healthz 的 ok 只代表"进程能答话"。
        // 档位承诺的两个运行时（python/node）看得见才算真就绪：否则 Task 13 会在一 Node 不在 PATH 的
        // 容器里装包，失败原因要到那时才冒出来（README 的 /healthz 一节就是这个意思）。
        //
        // 这个循环按截止时刻走，不按轮数：每轮的 /healthz 自己带 HEALTHZ_WAIT_SECONDS 秒 HTTP 等待，
        // 按轮数计窗口时最坏是 轮数 × (5 + 1) 秒而不是窗口那 15 秒（复核实测的就是这条最坏路径），
        // 而 SandboxGateway 把 timeoutSeconds 就叫"等待上限"——Task 13 的 STARTING 预算照那个词算。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(healthzWindowSeconds);
        String problem = "还没问过";
        while (true) {
            problem = healthzProblem(client, handle);
            if (problem == null) {
                return;
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(Math.min(HEALTHZ_POLL_INTERVAL_MS,
                    Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))));
            }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                problem = problem + "（等待被中断）";
                break;
            }
        }
        throw sandboxFailure(cluster, handle, "/healthz", SandboxFailureException.Reason.HEALTHZ_NOT_READY,
            SandboxFailureException.NO_HTTP_STATUS,
            "Pod ready 但 /healthz 不达标（" + problem + "，" + healthzWindowSeconds + " 秒的窗口已用完）；日志尾部="
                + tailQuiet(client, handle, LOG_TAIL_LINES), null);
    }

    /**
     * 问一次 /healthz。
     *
     * @param client 集群客户端
     * @param handle Pod 定位
     * @return 不达标的原因；达标返回 null
     */
    private String healthzProblem(KubernetesClient client, SandboxHandle handle) {
        try {
            HttpResponse<String> response = send(client, proxyPath(handle, "/healthz"), "GET", null,
                HEALTHZ_WAIT_SECONDS);
            if (response == null) {
                return "没有响应";
            }
            if (response.code() != 200) {
                return "HTTP " + response.code() + " " + summary(response.body());
            }
            String body = response.body() == null ? "{}" : response.body();
            if (!JSONUtil.isTypeJSONObject(body)) {
                return "响应不是 JSON：" + summary(body);
            }
            JSONObject json = JSONUtil.parseObj(body);
            if (!json.getBool("ok", false)) {
                return "ok=false：" + json.getStr("detail", "");
            }
            String python = json.getStr("python", "");
            String node = json.getStr("node", "");
            if (python.isBlank() || node.isBlank()) {
                return "运行时没看得见：python='" + python + "' node='" + node + "'（DEV 档两个都要有）";
            }
            return null;
        }
        catch (IOException | RuntimeException ex) {
            // 这里只回原因，不抛也不记日志：一个窗口里要问十几轮，每轮一条 warn 会把日志冲满，
            // 真正要记的那一次由 waitReady 的出口统一做。
            return describe(ex);
        }
    }

    @Override
    public void deletePod(K8sCluster cluster, SandboxHandle handle) {
        KubernetesClient client = clientOf(cluster);
        // 幂等只针对"Pod 本来就不在"（fabric8 的 delete() 对 404 不抛）。RBAC、连接层的问题不许
        // 顺手被这一句吃掉：回收器（Task 14）要能分清"已上报删除"和"没删成"，否则配额被无限期占着。
        podRun(cluster, handle.namespace(), handle.podName(), "删除 Pod", () ->
            client.pods().inNamespace(handle.namespace()).withName(handle.podName()).delete());
    }

    /**
     * 对账的判据（Ruling 46，spec §6 那句"按 {@code pod_uid} 对账"在这里落地）。
     *
     * <p><b>三条，缺一不可</b>：①按名字查不到对象 → 没了；②{@code handle.podUid()} 非空而查到的
     * {@code metadata.uid} 与它不等 → <b>我们那一个</b>没了（站在名字上的是另一个对象，
     * 里面刚装的依赖已经不在）；③查到的 {@code status.phase} 是 {@code Failed} 或 {@code Succeeded} → 没了。
     *
     * <p>第③条为什么必需：<b>被节点驱逐与 {@code OOMKilled} 的 Pod 对象仍然存在</b>（phase 是
     * {@code Failed}），只看"同名 Pod 还在不在"会把一个已经死掉的沙盒一直判成"还在"，
     * 于是它占着 {@code uk_agent_active} 的额度而回收器（Task 14）永远收不到它——
     * 这一条判据弱化成名字级检查，等于把兜底回收器最要紧的那两类漏掉。
     * 第②条同理：驱逐后重建的同名 Pod 是"另一个容器"，认成原来那个就会把命令发进一个空环境里。
     *
     * <p>{@code podUid} 是<b>空串</b>时跳过第②条（老行、或 {@code createPod} 没交出 uid 的半成品行
     * 根本没有可比的身份，只能靠存在性与 phase）；拿空串去比会把每一条这种行都判成丢失，
     * 那是"误杀一个还在跑的沙盒"这一侧的错，不许犯。查到的对象缺 {@code metadata}/{@code status}
     * 时同样只按能问到的那几条判。
     *
     * <p>问不成（RBAC、连接层）由 {@link #podCall} 抛沙箱级异常而不是退成 {@code false}：
     * "确认还在"与"没确认成"在回收器那边是两个处置，混成一个就是把工作正常的沙盒判死。
     *
     * @param cluster 集群
     * @param handle  Pod 定位（uid 可为空串）
     * @return 我们那一个 Pod 是否已经不在集群里了
     */
    @Override
    public boolean podGone(K8sCluster cluster, SandboxHandle handle) {
        KubernetesClient client = clientOf(cluster);
        Pod found = podCall(cluster, handle.namespace(), handle.podName(), "查询 Pod 是否还在", () ->
            client.pods().inNamespace(handle.namespace()).withName(handle.podName()).get());
        if (found == null) {
            return true;
        }
        String uid = found.getMetadata() == null ? null : found.getMetadata().getUid();
        // uid 空串 = 这一行没有可比的身份（SandboxHandle 的契约），比较整条跳过而不是"比不上就算没了"
        if (StrUtil.isNotBlank(handle.podUid()) && uid != null && !uid.equals(handle.podUid())) {
            log.warn("集群 {} 里同名 Pod 的 uid 不是账上那一个：{}/{} 账上={} 查到={}，按丢失处理",
                cluster.getConnCode(), handle.namespace(), handle.podName(), handle.podUid(), uid);
            return true;
        }
        String phase = found.getStatus() == null ? null : found.getStatus().getPhase();
        return PHASE_FAILED.equals(phase) || PHASE_SUCCEEDED.equals(phase);
    }

    @Override
    public String tailLogs(K8sCluster cluster, SandboxHandle handle, int lines) {
        return tailQuiet(clientOf(cluster), handle, lines);
    }

    /**
     * 取日志尾部，取不到只回一句话不抛——它在失败消息的拼装路径上，那儿不能再炸一次。
     *
     * @param client 集群客户端
     * @param handle Pod 定位
     * @param lines  行数（非正数退回 {@link #LOG_TAIL_LINES}）
     * @return 压成一行并限长的日志尾部
     */
    private String tailQuiet(KubernetesClient client, SandboxHandle handle, int lines) {
        int tail = lines > 0 ? lines : LOG_TAIL_LINES;
        try {
            String text = client.pods().inNamespace(handle.namespace()).withName(handle.podName())
                .tailingLines(tail).getLog();
            return text == null ? "" : StrUtil.maxLength(text.replace('\n', ' '), 400);
        }
        catch (RuntimeException ex) {
            return "（取日志失败：" + describe(ex) + "）";
        }
    }

    @Override
    public ExecResult exec(K8sCluster cluster, SandboxHandle handle, String command, long timeoutSeconds) {
        // 夹到 [1, 容器侧 MAX_TIMEOUT]，本侧等待与写进入参的那个数都从夹好后的值推出来。
        long containerSeconds = clampExecTimeout(timeoutSeconds);
        JSONObject body = new JSONObject();
        body.set("command", command);
        body.set("timeout_seconds", containerSeconds);
        String agentPath = "/exec";
        JSONObject json = requireKey(cluster, handle, agentPath,
            post(cluster, handle, agentPath, body.toString(), containerSeconds + TIMEOUT_SLACK_SECONDS),
            "exit_code");
        // 类型也要验：getInt(.., -1) 会把字符串 "0" 静默转成 0（"假成功"从另一扇门进来——
        // 模型看见"命令跑了，退出码 0"），把 "abc"/数组/null 一律降成 -1（看见"跑了但没结果"）。
        // 形状不对按 BAD_ENVELOPE 处置，与 entries 里混进非对象同一条路。
        Object exitCode = json.get("exit_code");
        if (!(exitCode instanceof Number number)) {
            throw badEnvelope(cluster, handle, agentPath,
                "exit_code 不是数字：" + summary(String.valueOf(exitCode)), null);
        }
        // 网关自己再限一层：agent 的 64 KiB 是字段值上限，线路上的字节数还要被 ensure_ascii 顶大一截
        Clip stdout = clipBytes(json.getStr("stdout", ""), properties.getStdoutLimitBytes());
        Clip stderr = clipBytes(json.getStr("stderr", ""), properties.getStdoutLimitBytes());
        return new ExecResult(number.intValue(), stdout.text(), stderr.text(),
            json.getBool("truncated", false) || stdout.truncated() || stderr.truncated());
    }

    @Override
    public FileContent readFile(K8sCluster cluster, SandboxHandle handle, String path) {
        JSONObject body = new JSONObject();
        body.set("path", path);
        String agentPath = "/files/read";
        // truncated 必须带出去：README 把它定为"这段是不是全文"的唯一权威，容器侧读到 64 KiB 就截。
        JSONObject json = requireKey(cluster, handle, agentPath,
            post(cluster, handle, agentPath, body.toString(), FILE_WAIT_SECONDS), "content");
        return new FileContent(json.getStr("content", ""), json.getBool("truncated", false));
    }

    @Override
    public void writeFile(K8sCluster cluster, SandboxHandle handle, String path, String content) {
        JSONObject body = new JSONObject();
        body.set("path", path);
        body.set("content", content);
        post(cluster, handle, "/files/write", body.toString(), FILE_WAIT_SECONDS);
    }

    @Override
    public FileListing listFiles(K8sCluster cluster, SandboxHandle handle, String path) {
        JSONObject body = new JSONObject();
        body.set("path", path == null || path.isBlank() ? "." : path);
        String agentPath = "/files/list";
        JSONObject json = requireKey(cluster, handle, agentPath,
            post(cluster, handle, agentPath, body.toString(), FILE_WAIT_SECONDS), "entries");
        JSONArray entries = json.getJSONArray("entries");
        List<SandboxFileEntry> result = new ArrayList<>();
        if (entries != null) {
            for (Object item : entries) {
                result.add(toEntry(cluster, handle, agentPath, item));
            }
        }
        // 容器侧 ENTRY_LIMIT=2000，超了只给前 2000 条并把这一位置成 true：少了这一位，
        // 调用方会把"看上去就这些"当成"目录里就这些"。
        return new FileListing(result, json.getBool("truncated", false));
    }

    /**
     * 一条目录项。cast 包在档位之内：agent 的形状里 {@code entries} 全是对象，混进字符串/数组
     * 说明容器侧不是这份代码认的那个 agent（版本失配或中间有人代答），那是沙箱级，
     * 不该以 {@code ClassCastException} 逃出两档契约。
     *
     * @param cluster   集群
     * @param handle    Pod
     * @param agentPath 哪条路径
     * @param item      数组里的一项
     * @return 条目
     */
    private SandboxFileEntry toEntry(K8sCluster cluster, SandboxHandle handle, String agentPath, Object item) {
        if (!(item instanceof JSONObject entry)) {
            throw sandboxFailure(cluster, handle, agentPath, SandboxFailureException.Reason.BAD_ENVELOPE, 200,
                "entries 里有一条不是对象：" + summary(String.valueOf(item)), null);
        }
        long size;
        try {
            size = entry.getLong("size", 0L);
        }
        catch (NumberFormatException | NullPointerException ex) {
            throw sandboxFailure(cluster, handle, agentPath, SandboxFailureException.Reason.BAD_ENVELOPE, 200,
                "size 不是数字：" + summary(String.valueOf(entry.get("size"))), ex);
        }
        return new SandboxFileEntry(entry.getStr("name"), entry.getBool("dir", false), size);
    }

    /**
     * POST 到 pod proxy，按容器侧的分档规则把结果分成两档（README 的错误表）。
     *
     * <p>返回的是<b>已经校验过</b>的 JSON 对象：2xx 那一支也在本方法负责的范围里，调用方不必再解一次，
     * 也不会出现"200 但 body 是 HTML/数组/K8s Status"解出 {@code JSONException} 逃出档位这种事
     * （复核的 Important 2 就是这条）。
     *
     * @param cluster     集群
     * @param handle      Pod
     * @param agentPath   agent 侧路径，如 /exec
     * @param json        请求体
     * @param waitSeconds HTTP 层等待秒数，必须大于容器侧超时
     * @return 校验过的响应体（agent 形状的对象）
     * @throws SandboxInstructionException 4xx 且响应体是 agent 的形状（这条指令的问题）
     * @throws SandboxUnavailableException  其余一切非 2xx、2xx 但形状不对、连不上、超上限（这个沙箱的问题）
     */
    private JSONObject post(K8sCluster cluster, SandboxHandle handle, String agentPath, String json,
                            long waitSeconds) {
        KubernetesClient client = clientOf(cluster);
        int requestBytes = utf8Bytes(json);
        if (requestBytes > MAX_REQUEST_BODY_BYTES) {
            // 工具级：大到还没出网关就被拦下，那一趟请求根本没发到容器。
            throw new SandboxInstructionException(413, agentPath,
                "入参 " + requestBytes + " 字节，超过网关上限 " + MAX_REQUEST_BODY_BYTES + " 字节：分成多次写",
                false);
        }
        HttpResponse<String> response;
        try {
            response = send(client, proxyPath(handle, agentPath), "POST", json, waitSeconds);
        }
        catch (SandboxFailureException alreadyTiered) {
            throw alreadyTiered;   // 连 masterUrl/执行通道都拿不到那种已经是沙箱级了，不许二次包装成 TRANSPORT_FAILURE
        }
        catch (IOException | RuntimeException ex) {
            // 连不上、读超时、客户端已关——README 把"没有 HTTP 语义"那一档划给沙箱级
            throw sandboxFailure(cluster, handle, agentPath,
                SandboxFailureException.Reason.TRANSPORT_FAILURE, SandboxFailureException.NO_HTTP_STATUS,
                "访问沙箱执行面失败：" + describe(ex), ex);
        }
        int code = response == null ? -1 : response.code();
        String body = response == null ? null : response.body();
        if (response != null && HttpResponse.isSuccessful(code)) {
            String text = body == null ? "{}" : body;
            return agentEnvelope(cluster, handle, agentPath,
                withinResponseCap(cluster, handle, agentPath, text));
        }
        if (code >= 400 && code < 500 && isAgentShaped(body)) {
            throw instructionFailure(agentPath, code, body);
        }
        // 非 2xx 的归属：kind:"Status" 是 API Server 替 Pod 答的话（RBAC 403 / Pod 不在 404），
        // 其余是 agent 自己的 5xx（缺二进制、磁盘故障）。两类的人不一样，档位都是沙箱级。
        throw sandboxFailure(cluster, handle, agentPath,
            isK8sStatus(body) ? SandboxFailureException.Reason.API_SERVER_STATUS
                : SandboxFailureException.Reason.HTTP_ERROR, code,
            "沙箱执行面返回 " + code + "：" + summary(body), null);
    }

    /**
     * 2xx 的响应体是不是 agent 的形状（{@link #post} 成功分支的内部一步）。
     *
     * <p>三种"看起来成功"的假象在这里挡掉：不是 JSON 对象（HTML 错误页、纯数组）、
     * 是 K8s 的 {@code Status}（API Server 或中间层替 Pod 答的话），以及——由
     * {@link #requireKey} 那一步——少了这一条路径本该有的键（{@code exit_code}/{@code content}/
     * {@code entries}）。最后一种在旧写法里长成"一次没有输出的成功执行"，是最难查的。
     *
     * @param cluster   集群
     * @param handle    Pod
     * @param agentPath 哪条路径
     * @param body      已经过上限检查的响应体
     * @return 解析好的 JSON 对象
     */
    private JSONObject agentEnvelope(K8sCluster cluster, SandboxHandle handle, String agentPath, String body) {
        if (!JSONUtil.isTypeJSONObject(body)) {
            throw badEnvelope(cluster, handle, agentPath,
                "响应体不是 JSON 对象（镜像里的 agent 与这份代码不是同一版本？或中间有人代答）：" + summary(body),
                null);
        }
        JSONObject json;
        try {
            json = JSONUtil.parseObj(body);
        }
        catch (RuntimeException ex) {
            throw badEnvelope(cluster, handle, agentPath, "响应体解不开：" + describe(ex), ex);
        }
        if (STATUS_KIND.equals(json.getStr("kind"))) {
            throw sandboxFailure(cluster, handle, agentPath, SandboxFailureException.Reason.API_SERVER_STATUS, 200,
                "2xx 但响应体是 K8s 的 Status——那不是 agent 答的话（"
                    + json.getStr("reason", "无 reason") + "：" + json.getStr("message", "无 message")
                    + "），不算一次成功执行", null);
        }
        return json;
    }

    /**
     * 这一条路径该有的键在不在。
     *
     * @param cluster   集群
     * @param handle    Pod
     * @param agentPath 哪条路径
     * @param json      已校验形状的对象
     * @param key       必须存在的键
     * @return 原样返回 json
     */
    private JSONObject requireKey(K8sCluster cluster, SandboxHandle handle, String agentPath, JSONObject json,
                                  String key) {
        if (!json.containsKey(key)) {
            throw badEnvelope(cluster, handle, agentPath,
                "2xx 的响应体里没有 " + key + "，不能当成一次成功的结果：" + summary(json.toString()), null);
        }
        return json;
    }

    /**
     * @param cluster   集群
     * @param handle    Pod
     * @param agentPath 哪条路径
     * @param detail    这一档自己的那句话
     * @param cause     底层原因，可为 null
     * @return 形状不对那一档的异常
     */
    private SandboxUnavailableException badEnvelope(K8sCluster cluster, SandboxHandle handle, String agentPath,
                                                    String detail, Throwable cause) {
        return sandboxFailure(cluster, handle, agentPath, SandboxFailureException.Reason.BAD_ENVELOPE, 200,
            detail, cause);
    }

    /**
     * 取该集群的客户端。
     *
     * <p>{@code K8sClientFactory.clientFor} 按约定会抛（缺 update_time / 地址漂移 / 解不开密文）。
     * 那些都是"这个集群现在不能用"，不是"这条指令写错了"，所以落沙箱级，消息按同一口径带集群名。
     *
     * @param cluster 集群行
     * @return 共享客户端（不要 close）
     */
    private KubernetesClient clientOf(K8sCluster cluster) {
        try {
            return clients.of(cluster);
        }
        catch (RuntimeException ex) {
            throw sandboxFailure(cluster, null, null, SandboxFailureException.Reason.CLIENT_UNAVAILABLE,
                SandboxFailureException.NO_HTTP_STATUS,
                "集群客户端建不起来（不是这条指令的问题）：" + describe(ex), ex);
        }
    }

    /**
     * Pod 侧的 K8s API 调用（有返回值那一类）包进档位。
     *
     * <p>不包的话 {@code KubernetesClientException} 会裸逃进 Task 13 的 {@code finally} 与
     * Task 14 的回收循环——那两处 catch 的是沙箱失败，裸逃等于"这一整轮扫描中断"。
     *
     * @param cluster   集群
     * @param namespace 命名空间（只为拼消息，不参与调用）
     * @param podName   Pod 名（同上）
     * @param what      在做什么（进消息用）
     * @param call      真正的 DSL 调用
     * @return 调用结果
     */
    private <T> T podCall(K8sCluster cluster, String namespace, String podName, String what, Supplier<T> call) {
        try {
            return call.get();
        }
        catch (SandboxFailureException alreadyTiered) {
            throw alreadyTiered;   // 已经在两档之内，不许二次包装
        }
        catch (RuntimeException ex) {
            throw sandboxFailure(cluster, namespace, podName, null,
                SandboxFailureException.Reason.POD_API_FAILURE, httpStatusOf(ex),
                what + " 失败：" + describe(ex), ex);
        }
    }

    /**
     * {@link #podCall} 的无返回值版本。
     *
     * @param cluster   集群
     * @param namespace 命名空间
     * @param podName   Pod 名
     * @param what      在做什么
     * @param call      真正的 DSL 调用
     */
    private void podRun(K8sCluster cluster, String namespace, String podName, String what, Runnable call) {
        podCall(cluster, namespace, podName, what, () -> {
            call.run();
            return null;
        });
    }

    /**
     * 沙箱级失败的唯一出口：消息一律带集群与 Pod 的身份，并在这里记<b>一次</b>日志。
     *
     * @param cluster    集群（取 connCode）
     * @param handle     Pod，可为 null（集群客户端那一档还没有 Pod 身份）
     * @param agentPath  agent 路径，Pod 生命周期那几条是 null
     * @param reason     结构化原因
     * @param httpStatus 已知状态码，没有传 {@link SandboxFailureException#NO_HTTP_STATUS}
     * @param detail     这一档自己的那句话
     * @param cause      底层原因，可为 null
     * @return 要抛出去的异常（写成返回值是为了 {@code throw sandboxFailure(...)} 这种用法读起来顺）
     */
    private SandboxUnavailableException sandboxFailure(K8sCluster cluster, SandboxHandle handle, String agentPath,
                                                       SandboxFailureException.Reason reason, int httpStatus,
                                                       String detail, Throwable cause) {
        return sandboxFailure(cluster, handle == null ? null : handle.namespace(),
            handle == null ? null : handle.podName(), agentPath, reason, httpStatus, detail, cause);
    }

    /**
     * {@link #sandboxFailure} 那一条的字符串形态：Pod 生命周期与集群客户端那几条手上只有名字，没有 handle。
     *
     * @param cluster    集群
     * @param namespace  命名空间，可为 null
     * @param podName    Pod 名，可为 null
     * @param agentPath  agent 路径，可为 null
     * @param reason     结构化原因
     * @param httpStatus 已知状态码
     * @param detail     这一档自己的那句话
     * @param cause      底层原因，可为 null
     * @return 要抛出去的异常
     */
    private SandboxUnavailableException sandboxFailure(K8sCluster cluster, String namespace, String podName,
                                                       String agentPath, SandboxFailureException.Reason reason,
                                                       int httpStatus, String detail, Throwable cause) {
        String message = "沙箱故障（" + where(cluster, namespace, podName)
            + (agentPath == null ? "" : "，路径 " + agentPath)
            + "，原因 " + reason + "）：" + detail;
        if (cause == null) {
            log.warn(message);
        }
        else {
            log.warn(message, cause);
        }
        return new SandboxUnavailableException(reason, agentPath, httpStatus, message, cause);
    }

    /**
     * @param cluster   集群行
     * @param namespace 命名空间
     * @param podName   Pod 名
     * @return 每条沙箱级消息开头那个身份串；集群名在最前，多集群时不必挨个试
     */
    private static String where(K8sCluster cluster, String namespace, String podName) {
        String connCode = cluster == null ? "未知" : String.valueOf(cluster.getConnCode());
        if (podName == null || podName.isBlank()) {
            return "集群 " + connCode;
        }
        return "集群 " + connCode + "，Pod " + StrUtil.blankToDefault(namespace, "未知") + "/" + podName;
    }

    /**
     * 等就绪那次调用到底该算哪一档。
     *
     * <p>{@code waitUntilReady} 超时和"这个 Pod 根本没权限看"在旧写法里长成同一句话。这里读的是
     * {@link KubernetesClientException#getCode()} 那个<b>字段</b>，不是消息字串：401/403/404 是
     * API 层面就拒了（凭据、RBAC、Pod 不存在），归 {@link SandboxFailureException.Reason#POD_API_FAILURE}
     * 并把状态码带出去；其余（含超时用的 0/无状态码）才是"这个 Pod 起不来"。
     *
     * @param ex waitUntilReady 抛出来的异常
     * @return 对应的档
     */
    private static SandboxFailureException.Reason readyFailureReason(RuntimeException ex) {
        int code = httpStatusOf(ex);
        if (code == 401 || code == 403 || code == 404) {
            return SandboxFailureException.Reason.POD_API_FAILURE;
        }
        return SandboxFailureException.Reason.POD_NOT_READY;
    }

    /**
     * @param ex 异常
     * @return fabric8 带出来的 HTTP 状态码；没有就 {@link SandboxFailureException#NO_HTTP_STATUS}
     */
    private static int httpStatusOf(Throwable ex) {
        if (ex instanceof KubernetesClientException kce) {
            int code = kce.getCode();
            if (code > 0) {
                return code;
            }
        }
        return SandboxFailureException.NO_HTTP_STATUS;
    }

    /**
     * 把 agent 的 4xx 变成结构化工具级失败。
     *
     * <p>{@code detail} 是给人和模型看的那句；可重试只认"沙箱正忙"：优先看 agent 的机器可读位
     * {@code code:"busy"}，老镜像没这一位时退回字串匹配（镜像与网关不必同版本发布）。
     *
     * @param agentPath 哪条路径拒的
     * @param code      4xx 状态码
     * @param body      响应体
     * @return 要抛出去异常
     */
    private static SandboxInstructionException instructionFailure(String agentPath, int code, String body) {
        String detail = summary(body);
        boolean retryable = false;
        try {
            JSONObject json = JSONUtil.parseObj(body);
            detail = json.getStr("detail", detail);
            retryable = BUSY_CODE.equals(json.getStr("code")) || detail.contains(BUSY_DETAIL);
        }
        catch (RuntimeException ex) {
            // 能走到这儿说明 isAgentShaped 已经认过是 JSON 对象，解不开就沿用摘要
        }
        return new SandboxInstructionException(code, agentPath, detail, retryable);
    }

    /**
     * 这个 4xx 是 agent 回的还是 API Server 回的。
     *
     * <p>404 有两个来源：agent 说"没这条路由"（{@code {"ok":false,"detail":"not found"}}）是这条指令的事，
     * API Server 说"没有这个 Pod"（{@code {"kind":"Status",…}}）是沙箱的事——后者要是也按工具级报，
     * Pod 被节点驱逐之后模型会一直重试一条没人执行的命令。响应不是 JSON 也算沙箱级（README 同一条）。
     *
     * @param body 响应体
     * @return true 表示形状来自容器里的 agent
     */
    private static boolean isAgentShaped(String body) {
        if (body == null || body.isBlank() || !JSONUtil.isTypeJSONObject(body)) {
            return false;
        }
        return !isK8sStatus(body);
    }

    /**
     * @param body 响应体
     * @return true 表示这是 K8s 那份 {@code kind:"Status"} 对象（不是 agent 答的话）
     */
    private static boolean isK8sStatus(String body) {
        if (body == null || body.isBlank() || !JSONUtil.isTypeJSONObject(body)) {
            return false;
        }
        try {
            return STATUS_KIND.equals(JSONUtil.parseObj(body).getStr("kind"));
        }
        catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * @param cluster   集群
     * @param handle    Pod
     * @param agentPath 哪条路径
     * @param body      响应体
     * @return 原样返回，超过 {@link #MAX_RESPONSE_BYTES} 就改抛沙箱级失败
     */
    private String withinResponseCap(K8sCluster cluster, SandboxHandle handle, String agentPath, String body) {
        int bytes = utf8Bytes(body);
        if (bytes > MAX_RESPONSE_BYTES) {
            throw sandboxFailure(cluster, handle, agentPath, SandboxFailureException.Reason.RESPONSE_TOO_LARGE, 200,
                "响应 " + bytes + " 字节，超过网关上限 " + MAX_RESPONSE_BYTES
                    + " 字节：镜像里的截断口径与这份代码不是同一版本", null);
        }
        return body;
    }

    /**
     * @return agent 侧路径的完整 proxy 路径（形状单独成函数：它是 URL 拼装里唯一会被写错的一段）
     */
    static String proxyPath(SandboxHandle handle, String agentPath, int port) {
        return "/api/v1/namespaces/" + handle.namespace() + "/pods/" + handle.podName() + ":" + port
            + "/proxy" + agentPath;
    }

    private String proxyPath(SandboxHandle handle, String agentPath) {
        return proxyPath(handle, agentPath, properties.getAgentPort());
    }

    /**
     * proxy 路径 → 绝对地址。
     *
     * <p>{@code uri(String)} 在 fabric8 7.8.0 的 Vert.x 后端只认绝对地址（实测
     * {@code MalformedURLException: no protocol}），而 {@code getMasterUrl()} 总带结尾斜杠，
     * 直接相加会留下 {@code //}。
     *
     * @param masterUrl 客户端的 master 地址
     * @param path      以 / 开头的集群内路径
     * @return 可以直接交给 {@code uri(String)} 的绝对地址
     */
    static String absoluteUrl(String masterUrl, String path) {
        String base = masterUrl.endsWith("/") ? masterUrl.substring(0, masterUrl.length() - 1) : masterUrl;
        return path.startsWith("/") ? base + path : base + "/" + path;
    }

    /**
     * 打 agent 的那条通道：零重试的派生客户端（见类 Javadoc 的"执行通道一次就是只有一次"）。
     *
     * @param client 集群客户端
     * @return 零重试的执行通道
     */
    private HttpClient agentChannel(KubernetesClient client) {
        HttpClient base;
        try {
            base = client.getHttpClient();
        }
        catch (RuntimeException ex) {
            throw new SandboxUnavailableException(SandboxFailureException.Reason.CLIENT_UNAVAILABLE,
                "客户端没有 HttpClient，执行通道无处可发", ex);
        }
        if (base == null) {
            throw new SandboxUnavailableException(SandboxFailureException.Reason.CLIENT_UNAVAILABLE,
                "客户端的 HttpClient 是 null，执行通道无处可发");
        }
        HttpClient cached = agentChannels.get(base);
        if (cached != null) {
            return cached;
        }
        HttpClient derived;
        try {
            derived = base.newBuilder().tag(agentChannelRetryConfig(client)).build();
        }
        catch (RuntimeException ex) {
            // 拿不出零重试的通道就宁可不发：用会重发的通道打 /exec 等于把模型写的命令重跑最多 11 次
            throw new SandboxUnavailableException(SandboxFailureException.Reason.CLIENT_UNAVAILABLE,
                "派生不出零重试的执行通道：" + describe(ex), ex);
        }
        if (derived == null) {
            throw new SandboxUnavailableException(SandboxFailureException.Reason.CLIENT_UNAVAILABLE,
                "派生不出零重试的执行通道：newBuilder().build() 返回 null");
        }
        agentChannels.put(base, derived);
        return derived;
    }

    /**
     * 执行通道要的 {@link RequestConfig} 标签：只改重试次数，其余字段沿用该集群客户端的配置
     * （impersonation、requestTimeout 那些都在这份对象里，整个覆盖成默认值就是悄悄改语义）。
     *
     * @param client 集群客户端
     * @return 重试次数为 {@link #AGENT_HTTP_RETRY_LIMIT} 的标签
     */
    static RequestConfig agentChannelRetryConfig(KubernetesClient client) {
        RequestConfig inherited = null;
        try {
            Config config = client == null ? null : client.getConfiguration();
            inherited = config == null ? null : config.getRequestConfig();
        }
        catch (RuntimeException ex) {
            // 测试里给的是 mock，拿不到 Config：从 fabric8 自己的默认值起步就够了
            inherited = null;
        }
        RequestConfigBuilder builder = inherited == null
            ? new RequestConfigBuilder()
            : new RequestConfigBuilder(inherited);
        return builder.withRequestRetryBackoffLimit(AGENT_HTTP_RETRY_LIMIT).build();
    }

    /**
     * 容器侧超时的合法区间。夹完再算本侧等待，两个数字永远同向。
     *
     * @param timeoutSeconds 调用方给的秒数
     * @return 夹到 [{@link #MIN_EXEC_TIMEOUT_SECONDS}, {@link #MAX_EXEC_TIMEOUT_SECONDS}] 的值
     */
    static long clampExecTimeout(long timeoutSeconds) {
        if (timeoutSeconds < MIN_EXEC_TIMEOUT_SECONDS) {
            return MIN_EXEC_TIMEOUT_SECONDS;
        }
        return Math.min(timeoutSeconds, MAX_EXEC_TIMEOUT_SECONDS);
    }

    /**
     * 发一次请求。<b>只发一次</b>：重试已由 {@link #agentChannel} 掐掉，本方法也不自己补第二次。
     *
     * @param client      集群客户端
     * @param path        proxy 路径
     * @param method      GET 或 POST
     * @param body        POST 的请求体，GET 传 null
     * @param waitSeconds HTTP 层等待秒数
     * @return 响应
     * @throws IOException 连不上、读超时、被中断。消息<b>永远非 null</b>：旧写法把
     *                     {@code TimeoutException.getMessage()}（就是 null）直接当消息用，
     *                     失败消息于是长成"…：java.io.IOException"，什么也没说；
     *                     现在明写"读超时 N 秒"
     */
    private HttpResponse<String> send(KubernetesClient client, String path, String method, String body,
                                      long waitSeconds) throws IOException {
        String url = absoluteUrl(masterUrl(client), path);
        HttpClient channel = agentChannel(client);
        HttpRequest.Builder builder = channel.newHttpRequestBuilder()
            .uri(url)
            .timeout(waitSeconds, TimeUnit.SECONDS);
        if ("POST".equals(method)) {
            builder.post("application/json", body);
        }
        HttpRequest request = builder.build();
        return await(channel.sendAsync(request, String.class), waitSeconds, method, path);
    }

    /**
     * 等那一次请求，超时就把 future 取消掉。
     *
     * <p>单独成函数有两个理由：一是 {@link #send} 那一段读起来只剩"拼装并发送"，等与取消归在这一处；
     * 二是"超时后必须 cancel"这条断言用 0 秒等待就能测，不必在测试里真等 5 秒。
     * {@code cancel(true)} 取消的是在飞的那一个 future（撤回不了已经在线路上的那一次）；
     * 重试上限已经是 0，本就没有"下一轮"可以让它去阻止——防重发的是 {@link #agentChannel} 那个
     * 零重试标签，cancel 管的是"这一次调用当场有个了结"。
     *
     * @param future      已经在飞的那一次请求
     * @param waitSeconds 本侧等待秒数
     * @param method      GET 或 POST（只为把消息说清楚）
     * @param path        打的是哪条路径（同上）
     * @return 响应
     * @throws IOException 超时、被中断、或传输自己失败；消息永远非 null
     */
    static HttpResponse<String> await(CompletableFuture<HttpResponse<String>> future, long waitSeconds,
                                      String method, String path) throws IOException {
        try {
            return future.get(waitSeconds, TimeUnit.SECONDS);
        }
        catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException(method + " " + path + " 的等待被中断", ex);
        }
        catch (TimeoutException ex) {
            future.cancel(true);
            throw new IOException(method + " " + path + " 读超时 " + waitSeconds + " 秒", ex);
        }
        catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            throw new IOException(method + " " + path + " 失败：" + describe(cause), cause);
        }
    }

    /**
     * 客户端的 master 地址。测试里的是 mock，取不到就报沙箱级——而不是 NPE 顶在失败消息上。
     *
     * @param client 集群客户端
     * @return 带结尾斜杠的 master 地址
     */
    private static String masterUrl(KubernetesClient client) {
        URL master = client.getMasterUrl();
        if (master == null) {
            throw new SandboxUnavailableException(SandboxFailureException.Reason.CLIENT_UNAVAILABLE,
                "客户端没有 masterUrl，proxy 路径无处可拼");
        }
        return master.toString();
    }

    /**
     * 按字节截断，切点落在 UTF-8 续字节上就往前退到字符边界——与 {@code agent.py} 的 {@code clip()}
     * 同一套算法（两侧都得说"字节"，也都不能劈开一个汉字）。
     *
     * @param value      原值
     * @param limitBytes 上限
     * @return 截断结果与是否截过
     */
    static Clip clipBytes(String value, int limitBytes) {
        if (value == null || value.isEmpty()) {
            return new Clip("", false);
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= limitBytes) {
            return new Clip(value, false);
        }
        int cut = Math.max(limitBytes, 0);
        while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
            cut--;
        }
        return new Clip(new String(bytes, 0, cut, StandardCharsets.UTF_8), true);
    }

    /**
     * @param text      截断后的文本
     * @param truncated 是否截过
     */
    record Clip(String text, boolean truncated) {
    }

    private static int utf8Bytes(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String summary(String body) {
        return body == null ? "" : StrUtil.maxLength(body.replaceAll("\\s+", " "), 300);
    }

    /**
     * 把异常说成一句人话：<b>消息为 null 的异常（IOException 常这样）不能让失败消息跟着空掉</b>。
     *
     * @param ex 异常，可为 null
     * @return "类名: 消息"，没有消息时只有类名
     */
    private static String describe(Throwable ex) {
        if (ex == null) {
            return "未知原因";
        }
        String message = ex.getMessage();
        return message == null || message.isBlank()
            ? ex.getClass().getSimpleName()
            : ex.getClass().getSimpleName() + ": " + message;
    }
}
