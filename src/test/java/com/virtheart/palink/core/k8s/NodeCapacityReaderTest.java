package com.virtheart.palink.core.k8s;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeConditionBuilder;
import io.fabric8.kubernetes.api.model.NodeList;
import io.fabric8.kubernetes.api.model.NodeListBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 这个类是 Task 6 留下的<b>测试欠账</b>（progress.md 里点名指派给 Task 13 补齐的四条口径），
 * 不是 Task 13 的新范围：
 *
 * <ol>
 *   <li>只累加 <b>Ready</b> 节点——NotReady 的节点allocatable 是 kubelet 报的旧数，按它算会把
 *       调度器根本不放 Pod 的节点当余量；</li>
 *   <li>读的是 <b>allocatable</b> 不是 capacity——capacity 含系统预留，按它算必然高估（类注释第 2 段）；</li>
 *   <li><b>任一</b> Ready 节点没带 allocatable 时整体算读不到（返回 null），不拼一个假的半总数；</li>
 *   <li>缓存语义：<b>命中不重读 API</b>（否则每建一个沙盒就全量 list nodes），而<b>读不到不进缓存</b>
 *       （否则一次 RBAC 抖动就把这个集群钉死在声明容量上 30 秒）。</li>
 * </ol>
 *
 * <p>外加原先那一条：降级只能靠日志被发现——返回值只是个 null，看不出是哪个集群、为什么。
 * 所以钉两件事：日志带集群名，异常整个交给 SLF4J（栈留得下来）。
 */
class NodeCapacityReaderTest {

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void attachAppender() {
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);     // 只收进内存里的列表，不把带栈的 warn 刷进裸跑输出
    }

    @AfterEach
    void detachAppender() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(NodeCapacityReader.class);
    }

    /**
     * 深桩只为了把 {@code client.nodes().list()} 那条链接通——本类只走这一次调用，
     * 桩 30–40 行是 fabric8 DSL 的正常代价（欠账里说了"需深桩 DSL"）。
     * 节点本身用真模型对象（{@link NodeBuilder}），判据 {@code Ready}/{@code allocatable} 才不是我们自己编的。
     *
     * <p>计数交出去的是那条 {@code nodes()} 操作面：{@code client.nodes()} 在打桩时就被深桩调过一次，
     * 只 {@code verify(client)} 会把桩那一次算成真实读取；而 {@code when(..)} 自己不计入 verify，
     * 所以 {@code list()} 的次数才是"真去列了几回节点"。
     */
    private record ClusterStub(KubernetesClient client,
                               NonNamespaceOperation<Node, NodeList, Resource<Node>> nodes) {
    }

    private static ClusterStub clusterWith(Node... nodes) {
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        NonNamespaceOperation<Node, NodeList, Resource<Node>> operation = client.nodes();
        when(operation.list()).thenReturn(new NodeListBuilder().withItems(List.of(nodes)).build());
        return new ClusterStub(client, operation);
    }

    /** {@code list nodes} 直接抛的那一档（RBAC 没给）：{@code read} 收成 null 并打一条带集群名的 warn。 */
    private static ClusterStub clusterThatThrows() {
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        NonNamespaceOperation<Node, NodeList, Resource<Node>> operation = client.nodes();
        when(operation.list()).thenThrow(new KubernetesClientException("nodes is forbidden"));
        return new ClusterStub(client, operation);
    }

    /** Ready=True 的节点，带 allocatable 的 cpu/memory 两列。 */
    private static Node readyNode(String cpu, String memory) {
        return node("True", cpu, memory);
    }

    /** Ready=False 的节点：数字照样带得全，但一律不许计进余量。 */
    private static Node notReadyNode(String cpu, String memory) {
        return node("False", cpu, memory);
    }

    /**
     * 造一个节点。
     *
     * <p>{@code capacity} 与 {@code allocatable} 在常规桩里<b>故意给成同一份</b>：
     * 这样"把读的那一列换成 capacity"这一处变异只能被
     * {@link #读的是allocatable而不是capacity()} 那一条（唯一把两列写成不同数的）打红，
     * 而不是顺手把三条依赖同一份数字的测试一起弄红——变异证据要的是"只红该红的那一条"。
     */
    private static Node node(String readyStatus, String cpu, String memory) {
        Map<String, Quantity> allocatable = new LinkedHashMap<>();
        if (cpu != null) {
            allocatable.put("cpu", Quantity.parse(cpu));
        }
        if (memory != null) {
            allocatable.put("memory", Quantity.parse(memory));
        }
        Map<String, Quantity> capacity = new LinkedHashMap<>(allocatable);
        return new NodeBuilder().withNewStatus()
            .withAllocatable(allocatable.isEmpty() ? null : allocatable)
            .withCapacity(capacity.isEmpty() ? null : capacity)
            .withConditions(new NodeConditionBuilder().withType("Ready").withStatus(readyStatus).build())
            .endStatus().build();
    }

    /** Ready 但一个容量都没报（{@code status.allocatable} 缺席）——fabric8 交出来的是<b>空 map</b>。 */
    private static Node readyWithoutAllocatable() {
        return new NodeBuilder().withNewStatus()
            .withConditions(new NodeConditionBuilder().withType("Ready").withStatus("True").build())
            .endStatus().build();
    }

    /** 另一种形状：{@code "allocatable": null}（Jackson 交出 null，走 {@code == null} 那一路）。 */
    private static Node readyWithNullAllocatable() {
        return new NodeBuilder().withNewStatus()
            .withAllocatable((Map<String, Quantity>) null)
            .withConditions(new NodeConditionBuilder().withType("Ready").withStatus("True").build())
            .endStatus().build();
    }

    @Test
    void 读不到容量时日志带上集群名并把异常交给SLF4J() {
        NodeCapacityReader reader = new NodeCapacityReader(null);

        // 客户端为空是"RBAC 不给 list nodes / 工厂没交出客户端"的最省事探针：load 在里面抛，read 收成 null
        assertThat(reader.read(null, "orb-prod")).isNull();

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("WARN");
            assertThat(event.getFormattedMessage()).contains("退回集群声明容量");
            // 子串 "orb-prod" 到处都是（异常消息里也可能有），要钉的是格式化参数里那个独立的集群名
            assertThat(event.getArgumentArray()).contains("orb-prod");
            // 只插 getMessage() 的话这里就是 null：NPE 的 message 是字面量 null，栈也一起丢了
            assertThat(event.getThrowableProxy()).isInstanceOf(ThrowableProxy.class);
        });
    }

    /** 口径 1：只有 Ready 节点进得了总数（NotReady 的与没有 conditions 的都不进）。 */
    @Test
    void 只累加Ready节点的容量而不是所有节点的() {
        ClusterStub cluster = clusterWith(
            readyNode("4", "8192Mi"),
            notReadyNode("16", "65536Mi"),
            new NodeBuilder().withNewStatus()
                .withAllocatable(Map.of("cpu", Quantity.parse("8"), "memory", Quantity.parse("32768Mi")))
                .endStatus().build());       // 没有 Ready 条件：调度器不会往那儿放 Pod

        NodeCapacityReader.Allocatable total = new NodeCapacityReader(null).read(cluster.client(), "orbstack");

        assertThat(total).isNotNull();
        assertThat(total.cpuMillis()).isEqualTo(4_000L);
        assertThat(total.memoryMb()).isEqualTo(8_192L);
    }

    /**
     * 口径 2：读的是 {@code allocatable} 而不是 {@code capacity}。
     * capacity 含系统预留（这一份桩里比 allocatable 大 4 倍），按它算等于把一个 3.5 核节点报成 16 核，
     * 而 {@code ClusterPool} 就照这个数放沙盒进去——真正的仲裁者是 K8s，调度失败时账上已经答应出去了。
     */
    @Test
    void 读的是allocatable而不是capacity() {
        Node node = new NodeBuilder().withNewStatus()
            .withCapacity(Map.of("cpu", Quantity.parse("16"), "memory", Quantity.parse("64Gi")))
            .withAllocatable(Map.of("cpu", Quantity.parse("3500m"), "memory", Quantity.parse("6Gi")))
            .withConditions(new NodeConditionBuilder().withType("Ready").withStatus("True").build())
            .endStatus().build();

        NodeCapacityReader.Allocatable total = new NodeCapacityReader(null)
            .read(clusterWith(node).client(), "orbstack");

        assertThat(total).isNotNull();
        assertThat(total.cpuMillis()).isEqualTo(3_500L);         // 不是 16_000
        assertThat(total.memoryMb()).isEqualTo(6 * 1_024L);      // 不是 65_536
    }

    /**
     * 口径 3：任一 Ready 节点没带 allocatable，整体算读不到（返回 null 走声明容量），
     * 而不是把拿得到的那几台拼成一个"看上去挺小的总数"——那会比伪造容量更糟：
     * 它既不是集群的真实余量，又带着"这是现读来的"的口气。
     *
     * <p>两种"没带"的形状都要挡，因为它们来自不同的地方：
     * <ul>
     *   <li>{@code status.allocatable} 这一项<b>根本没写</b>（kubelet 没报、或 RBAC 只给了部分字段）——
     *       fabric8 的 {@code NodeStatus} 把该字段初始化成空 {@code LinkedHashMap}，所以 Java 这里
     *       看见的是<b>空 map 而不是 null</b>，只判 {@code == null} 的那道闸在这一路上根本不触发
     *       （本任务补这条欠账时才发现的，实现已按两路都挡）；</li>
     *   <li>显式写了 {@code "allocatable": null} → Jackson 交出 null（{@code == null} 那一路）。</li>
     * </ul>
     */
    @Test
    void 任一Ready节点缺allocatable时整体算读不到而不是拼部分总数() {
        assertThat(new NodeCapacityReader(null)
            .read(clusterWith(readyNode("4", "8192Mi"), readyWithoutAllocatable()).client(), "orbstack")).isNull();
        assertThat(new NodeCapacityReader(null)
            .read(clusterWith(readyNode("4", "8192Mi"), readyWithNullAllocatable()).client(), "orbstack")).isNull();

        // 这一档走的是 load 判定"缺 map"，不是抛异常：那条降级日志属于另一条路（见最上面那条测试）
        assertThat(logs.list).isEmpty();
    }

    /**
     * 缓存语义三条都要钉：读到就命中（不重读 API），而<b>两种</b>"读不到"都不许进缓存——
     * 一条是 {@code load} 自己抛（RBAC），另一条是 {@code load} 交出 null（缺 allocatable）：
     * 后者走的正是 {@code read} 里 {@code if (value != null)} 那一道闸，只测前者的话把那道闸删掉照样绿。
     * 把 null 缓存下来的代价是这个集群按声明容量过 30 秒，而 RBAC 或 kubelet 可能下一秒就补好了。
     */
    @Test
    void 命中缓存不重读API而两种读不到都不进缓存() {
        ClusterStub ok = clusterWith(readyNode("4", "8192Mi"));
        NodeCapacityReader reader = new NodeCapacityReader(null);
        assertThat(reader.read(ok.client(), "orbstack")).isEqualTo(new NodeCapacityReader.Allocatable(4_000L, 8_192L));
        assertThat(reader.read(ok.client(), "orbstack")).isEqualTo(new NodeCapacityReader.Allocatable(4_000L, 8_192L));
        // 两次读只打了一次 list nodes：每建一个沙盒就全量列节点不是这个缓存存在的理由
        verify(ok.nodes(), times(1)).list();

        ClusterStub throwing = clusterThatThrows();
        NodeCapacityReader afterFailure = new NodeCapacityReader(null);
        assertThat(afterFailure.read(throwing.client(), "orb-prod")).isNull();
        assertThat(afterFailure.read(throwing.client(), "orb-prod")).isNull();
        verify(throwing.nodes(), times(2)).list();

        ClusterStub partial = clusterWith(readyNode("4", "8192Mi"), readyWithoutAllocatable());
        NodeCapacityReader afterNull = new NodeCapacityReader(null);
        assertThat(afterNull.read(partial.client(), "orb-prod")).isNull();
        assertThat(afterNull.read(partial.client(), "orb-prod")).isNull();
        verify(partial.nodes(), times(2)).list();
    }
}
