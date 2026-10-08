package com.virtheart.palink.core.k8s;

import com.virtheart.palink.core.sandbox.SandboxProperties;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeCondition;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 现读节点 allocatable 并做短 TTL 缓存。
 *
 * <p>为什么缓存：余量只用于"尽力而为"的准入判定（真正的仲裁者是 K8s，spec §2.3），
 * 为它每建一个沙盒就全量 list nodes 不值当。
 *
 * <p>为什么只读 allocatable 不读 capacity：allocatable 才是能分给 Pod 的量，
 * capacity 含系统预留，按它算必然高估。
 *
 * <p>读不到（受限账号、RBAC 不给 list nodes）返回 null，由 ClusterPool 退回声明容量——不伪造节点容量。
 */
@Slf4j
@Component
public class NodeCapacityReader {

    /** 缓存时长。集群容量变化很慢，30 秒够跟上，又不至于每次都真读。 */
    private static final Duration TTL = Duration.ofSeconds(30);

    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    /**
     * @param properties 沙盒配置；本类目前不读它——TTL 是常量，等真要配时这里就有用了。
     *                   测试构造传 null 也照样工作，因为没有任何字段从它取值。
     */
    public NodeCapacityReader(SandboxProperties properties) {
        // properties 暂不用：TTL 现在是常量。留着这个参数是因为 ClusterPool 的构造形状要能只换实现，
        // 真要调 TTL 时在配置里加一项即可，不先建没人用的配置项。
    }

    /**
     * 该集群所有 Ready 节点的 allocatable 之和。
     *
     * <p>读不到返回 null，由 ClusterPool 退回声明容量。失败日志必须带 connCode：多集群是常态，
     * 不写集群名就没人知道是哪一行退回了声明值。异常整个交给 SLF4J（不是只插
     * {@code getMessage()}——NPE 的 message 是字面量 null，那样连原因都看不见，栈也丢了）。
     *
     * @param client   集群客户端
     * @param connCode 集群业务码，缓存键，也是失败日志里的那个集群身份
     * @return 容量；读不到返回 null
     */
    public Allocatable read(KubernetesClient client, String connCode) {
        Entry cached = cache.get(connCode);
        if (cached != null && Instant.now().isBefore(cached.expiresAt())) {
            return cached.value();
        }
        try {
            Allocatable value = load(client);
            if (value != null) {
                cache.put(connCode, new Entry(value, Instant.now().plus(TTL)));
            }
            return value;
        }
        catch (RuntimeException ex) {
            log.warn("读集群 {} 的节点容量失败，退回集群声明容量：{}", connCode, ex.toString(), ex);
            return null;
        }
    }

    /**
     * 真去 list nodes 求和。失败以异常抛出去，由 {@link #read} 收——只有那里知道读的是哪个集群。
     *
     * @param client 集群客户端
     * @return 容量；有 Ready 节点没带 allocatable（null <b>或空 map</b>）时返回 null（不拼部分总数）
     */
    private Allocatable load(KubernetesClient client) {
        long cpuMillis = 0L;
        long memoryMb = 0L;
        for (Node node : client.nodes().list().getItems()) {
            if (!isReady(node)) {
                continue;
            }
            Map<String, Quantity> allocatable = node.getStatus().getAllocatable();
            // 空 map 也算"没带"：fabric8 的 NodeStatus 把这个字段初始化成空 LinkedHashMap，
            // 所以 API Server 压根没写 status.allocatable 时到这儿是 {}、不是 null——
            // 只判 null 的话这一整条节点就被当成"贡献 0 毫核"，拼出来的半总数会被拿去判准入。
            if (allocatable == null || allocatable.isEmpty()) {
                return null;    // 有一半读不到就当整体读不到，别拼一个假的总数
            }
            cpuMillis += cpuMillis(allocatable.get("cpu"));
            memoryMb += memoryMb(allocatable.get("memory"));
        }
        // 一个 Ready 节点都没有也算"读到了"，读到的是 0：这种集群不该按声明容量被选中，
        // 所以这里不能顺手改成 return null
        return new Allocatable(cpuMillis, memoryMb);
    }

    private static boolean isReady(Node node) {
        if (node.getStatus() == null || node.getStatus().getConditions() == null) {
            return false;
        }
        for (NodeCondition condition : node.getStatus().getConditions()) {
            if ("Ready".equals(condition.getType())) {
                return "True".equals(condition.getStatus());
            }
        }
        return false;
    }

    /** cpu 的 Quantity 是核数（"10"、"950m"），换算成毫核。 */
    private static long cpuMillis(Quantity quantity) {
        if (quantity == null) {
            return 0L;
        }
        return quantity.getNumericalAmount().multiply(BigDecimal.valueOf(1000)).longValue();
    }

    /** memory 的 Quantity 是字节（Ki/Mi/Gi 由 fabric8 换算），向下取整到 MB。 */
    private static long memoryMb(Quantity quantity) {
        if (quantity == null) {
            return 0L;
        }
        return quantity.getNumericalAmount()
            .divide(BigDecimal.valueOf(1024L * 1024L), 0, RoundingMode.DOWN).longValue();
    }

    private record Entry(Allocatable value, Instant expiresAt) {
    }

    /**
     * 集群容量。
     *
     * @param cpuMillis 可用毫核
     * @param memoryMb  可用 MB
     */
    public record Allocatable(long cpuMillis, long memoryMb) {

        /**
         * @param other 已占用量
         * @return 相减后的余量（允许为负，负数表示超卖，判定自然会放不下）
         */
        public Allocatable minus(Allocatable other) {
            return new Allocatable(cpuMillis - other.cpuMillis, memoryMb - other.memoryMb);
        }

        /**
         * @param needCpuMillis 需要的毫核
         * @param needMemoryMb  需要的 MB
         * @return 放不放得下
         */
        public boolean fits(long needCpuMillis, long needMemoryMb) {
            return cpuMillis >= needCpuMillis && memoryMb >= needMemoryMb;
        }
    }
}
