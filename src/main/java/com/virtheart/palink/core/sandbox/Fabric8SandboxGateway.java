package com.virtheart.palink.core.sandbox;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.virtheart.palink.core.k8s.K8sClientFactory;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
 * <p>失败分两档（{@code deploy/sandbox/README.md} 的错误表就是这两档）：
 * {@link SandboxInstructionException} = agent 明确回了 4xx 且响应体是 agent 的形状（这条指令的问题）；
 * {@link SandboxUnavailableException} = 5xx、连不上、响应不是 JSON、API Server 自己回的 4xx
 * （Pod 不在 / 凭据不对 / RBAC 不给），以及集群客户端压根建不起来。
 */
@Slf4j
@Component
public class Fabric8SandboxGateway implements SandboxGateway {

    /** HTTP 等待相对容器侧超时的余量：让容器先收尾，客户端再断开。 */
    private static final long TIMEOUT_SLACK_SECONDS = 10L;

    /** healthz 不通时取多少行日志进 stop_reason。 */
    private static final int LOG_TAIL_LINES = 60;

    /** 单次 /healthz 的 HTTP 等待秒数（探针用，短一点，窗口在 {@code waitReady} 那边）。 */
    private static final long HEALTHZ_WAIT_SECONDS = 5L;

    /** Pod ready 之后再给 agent 的运行时字段多少秒收敛窗口。 */
    private static final long HEALTHZ_WINDOW_SECONDS = 15L;

    /** 文件三次的 HTTP 等待秒数（容器侧没有对应的超时，纯粹是本侧的兜底）。 */
    private static final long FILE_WAIT_SECONDS = 30L;

    /**
     * 请求体上限。agent 侧只保证**字段值** ≤ 64 KiB，且 {@code /files/write} 的入参根本没有上限
     * （README 把"再限一层"划给本任务）：一次 100 MiB 的写入挤爆的是 Pod 的 2 Gi 临时存储，
     * 而模型一次工具调用本来也产不出那么多文本。超了就地拒绝——不占线路也不进 Pod。
     */
    private static final int MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024;

    /**
     * 响应体上限。按 README 的口径，两个 64 KiB 字段被 {@code ensure_ascii} 顶到约两倍也只有 ~256 KiB，
     * 再大就说明镜像里的截断口径和这份代码不是同一版本（旧镜像按码点截过：实测 393 KiB），
     * 那属于"沙箱不是我以为的那个沙箱"，按沙箱级失败处理而不是悄悄吃掉。
     */
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;

    /** agent 忙时的机器可读位（{@code agent.py} 的 {@code code} 字段）。 */
    private static final String BUSY_CODE = "busy";

    /** 老镜像没有 {@code code} 字段时的退路：按 detail 字串认。 */
    private static final String BUSY_DETAIL = "sandbox busy";

    private final ClusterClient clients;

    private final SandboxProperties properties;

    /** ready 之后的运行时收敛窗口；三参构造是给测试留的口子，生产用默认值。 */
    private final long healthzWindowSeconds;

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
     * @param clients             集群到客户端的口子
     * @param properties          端口与截断上限
     * @param healthzWindowSeconds ready 之后等运行时字段出现的窗口（生产别传小的）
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
        Pod created = client.pods().inNamespace(sandbox.getNamespace()).resource(pod).create();
        String uid = created.getMetadata() == null ? "" : created.getMetadata().getUid();
        return new SandboxHandle(sandbox.getNamespace(), sandbox.getPodName(), uid == null ? "" : uid);
    }

    @Override
    public void waitReady(K8sCluster cluster, SandboxHandle handle, long timeoutSeconds) {
        KubernetesClient client = clientOf(cluster);
        try {
            client.pods().inNamespace(handle.namespace()).withName(handle.podName())
                .waitUntilReady(timeoutSeconds, TimeUnit.SECONDS);
        }
        catch (RuntimeException ex) {
            throw new SandboxUnavailableException("Pod " + handle.podName() + " 未在 " + timeoutSeconds
                + " 秒内就绪：" + ex.getMessage() + "；日志尾部=" + tailQuiet(client, handle, LOG_TAIL_LINES), ex);
        }
        // ready 只代表探针/容器状态过关，而 /healthz 的 ok 只代表"进程能答话"。
        // 档位承诺的两个运行时（python/node）看得见才算真就绪：否则 Task 13 会在一 Node 不在 PATH 的
        // 容器里装包，失败原因要到那时才冒出来（README 的 /healthz 一节就是这个意思）。
        String problem = "还没问过";
        for (long waited = 0; waited < healthzWindowSeconds; waited += 1) {
            problem = healthzProblem(client, handle);
            if (problem == null) {
                return;
            }
            try {
                Thread.sleep(1000L);
            }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new SandboxUnavailableException("Pod " + handle.podName() + " ready 但 /healthz 不达标（"
            + problem + "）；日志尾部=" + tailQuiet(client, handle, LOG_TAIL_LINES));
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
            return ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }
    }

    @Override
    public void deletePod(K8sCluster cluster, SandboxHandle handle) {
        clientOf(cluster).pods().inNamespace(handle.namespace()).withName(handle.podName()).delete();
    }

    @Override
    public boolean podGone(K8sCluster cluster, SandboxHandle handle) {
        return clientOf(cluster).pods().inNamespace(handle.namespace()).withName(handle.podName()).get() == null;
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
            String log = client.pods().inNamespace(handle.namespace()).withName(handle.podName())
                .tailingLines(tail).getLog();
            return log == null ? "" : StrUtil.maxLength(log.replace('\n', ' '), 400);
        }
        catch (RuntimeException ex) {
            return "（取日志失败：" + ex.getMessage() + "）";
        }
    }

    @Override
    public ExecResult exec(K8sCluster cluster, SandboxHandle handle, String command, long timeoutSeconds) {
        JSONObject body = new JSONObject();
        body.set("command", command);
        body.set("timeout_seconds", timeoutSeconds);
        String response = post(cluster, handle, "/exec", body.toString(), timeoutSeconds + TIMEOUT_SLACK_SECONDS);
        JSONObject json = JSONUtil.parseObj(response);
        // 网关自己再限一层：agent 的 64 KiB 是字段值上限，线路上的字节数还要被 ensure_ascii 顶大一截
        Clip stdout = clipBytes(json.getStr("stdout", ""), properties.getStdoutLimitBytes());
        Clip stderr = clipBytes(json.getStr("stderr", ""), properties.getStdoutLimitBytes());
        return new ExecResult(json.getInt("exit_code", -1), stdout.text(), stderr.text(),
            json.getBool("truncated", false) || stdout.truncated() || stderr.truncated());
    }

    @Override
    public String readFile(K8sCluster cluster, SandboxHandle handle, String path) {
        JSONObject body = new JSONObject();
        body.set("path", path);
        return JSONUtil.parseObj(post(cluster, handle, "/files/read", body.toString(), FILE_WAIT_SECONDS))
            .getStr("content", "");
    }

    @Override
    public void writeFile(K8sCluster cluster, SandboxHandle handle, String path, String content) {
        JSONObject body = new JSONObject();
        body.set("path", path);
        body.set("content", content);
        post(cluster, handle, "/files/write", body.toString(), FILE_WAIT_SECONDS);
    }

    @Override
    public List<SandboxFileEntry> listFiles(K8sCluster cluster, SandboxHandle handle, String path) {
        JSONObject body = new JSONObject();
        body.set("path", path == null || path.isBlank() ? "." : path);
        JSONArray entries = JSONUtil
            .parseObj(post(cluster, handle, "/files/list", body.toString(), FILE_WAIT_SECONDS))
            .getJSONArray("entries");
        List<SandboxFileEntry> result = new ArrayList<>();
        if (entries == null) {
            return result;
        }
        for (Object item : entries) {
            JSONObject entry = (JSONObject) item;
            result.add(new SandboxFileEntry(entry.getStr("name"), entry.getBool("dir", false),
                entry.getLong("size", 0L)));
        }
        return result;
    }

    /**
     * POST 到 pod proxy，按容器侧的分档规则把结果分成两档（README 的错误表）。
     *
     * @param cluster     集群
     * @param handle      Pod
     * @param agentPath   agent 侧路径，如 /exec
     * @param json        请求体
     * @param waitSeconds HTTP 层等待秒数，必须大于容器侧超时
     * @return 响应体
     * @throws SandboxInstructionException 4xx 且响应体是 agent 的形状（这条指令的问题）
     * @throws SandboxUnavailableException  其余一切非 2xx、连不上、超上限（这个沙箱的问题）
     */
    private String post(K8sCluster cluster, SandboxHandle handle, String agentPath, String json, long waitSeconds) {
        KubernetesClient client = clientOf(cluster);
        int requestBytes = utf8Bytes(json);
        if (requestBytes > MAX_REQUEST_BODY_BYTES) {
            throw new SandboxInstructionException(413, agentPath,
                "入参 " + requestBytes + " 字节，超过网关上限 " + MAX_REQUEST_BODY_BYTES + " 字节：分成多次写",
                false);
        }
        HttpResponse<String> response;
        try {
            response = send(client, proxyPath(handle, agentPath), "POST", json, waitSeconds);
        }
        catch (IOException | RuntimeException ex) {
            // 连不上、读超时、客户端已关——README 把"没有 HTTP 语义"那一档划给沙箱级
            throw new SandboxUnavailableException("访问沙箱执行面失败（" + agentPath + "，Pod "
                + handle.podName() + "）：" + ex, ex);
        }
        int code = response == null ? -1 : response.code();
        String body = response == null ? null : response.body();
        if (response != null && HttpResponse.isSuccessful(code)) {
            return withinResponseCap(agentPath, body == null ? "{}" : body);
        }
        if (code >= 400 && code < 500 && isAgentShaped(body)) {
            throw instructionFailure(agentPath, code, body);
        }
        throw new SandboxUnavailableException("沙箱执行面返回 " + code + "（" + agentPath + "，Pod "
            + handle.podName() + "）：" + summary(body));
    }

    /**
     * 取该集群的客户端。
     *
     * <p>{@code K8sClientFactory.clientFor} 按约定会抛（缺 update_time / 地址漂移 / 解不开密文）。
     * 那些都是"这个集群现在不能用"，不是"这条指令写错了"，所以落沙箱级；消息必须带集群名——
     * 多集群是常态，不写名字运维只能挨个试（口径与 {@code ClusterPool} 的降级日志一致）。
     *
     * @param cluster 集群行
     * @return 共享客户端（不要 close）
     */
    private KubernetesClient clientOf(K8sCluster cluster) {
        try {
            return clients.of(cluster);
        }
        catch (RuntimeException ex) {
            String connCode = cluster == null ? "未知" : String.valueOf(cluster.getConnCode());
            log.warn("建不起集群 {} 的沙箱客户端：{}", connCode, ex.toString(), ex);
            throw new SandboxUnavailableException("集群 " + connCode + " 的客户端建不起来（沙箱级失败，"
                + "不是这条指令的问题）：" + ex, ex);
        }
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
        try {
            return !"Status".equals(JSONUtil.parseObj(body).getStr("kind"));
        }
        catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * @param agentPath 哪条路径
     * @param body      响应体
     * @return 原样返回，超过 {@link #MAX_RESPONSE_BYTES} 就改抛沙箱级失败
     */
    private String withinResponseCap(String agentPath, String body) {
        int bytes = utf8Bytes(body);
        if (bytes > MAX_RESPONSE_BYTES) {
            throw new SandboxUnavailableException("沙箱执行面在 " + agentPath + " 上返回 " + bytes
                + " 字节，超过网关上限 " + MAX_RESPONSE_BYTES + " 字节：镜像里的截断口径与这份代码不是同一版本");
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

    private HttpResponse<String> send(KubernetesClient client, String path, String method, String body,
                                      long waitSeconds) throws IOException {
        String url = absoluteUrl(masterUrl(client), path);
        HttpRequest.Builder builder = client.getHttpClient().newHttpRequestBuilder()
            .uri(url)
            .timeout(waitSeconds, TimeUnit.SECONDS);
        if ("POST".equals(method)) {
            builder.post("application/json", body);
        }
        HttpRequest request = builder.build();
        try {
            return client.getHttpClient().sendAsync(request, String.class).get(waitSeconds, TimeUnit.SECONDS);
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("等待被中断", ex);
        }
        catch (ExecutionException | TimeoutException ex) {
            throw new IOException(ex.getMessage(), ex);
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
            throw new SandboxUnavailableException("客户端没有 masterUrl，proxy 路径无处可拼");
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
}
