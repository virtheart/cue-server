package com.virtheart.palink.core.k8s;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.virtheart.palink.core.k8s.NodeCapacityReader.Allocatable;
import com.virtheart.palink.core.sandbox.SandboxProfile;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.mapper.K8sClusterMapper;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 选集群的口径（spec §2.3）：按 priority 升序、跳过余量不足的、读不到节点容量才退回声明值、
 * 全不足时报"集群池资源不足"并给出每个候选的余量与差额。
 *
 * <p>"读不到节点容量退回声明容量"这条要单独钉，因为它是唯一会让"我们以为放得下、K8s 说放不下"
 * 发生的分支——不许伪造节点容量，也不许在能读到节点容量时偷偷用声明值。
 *
 * <p>降级链不许断（spec §2.3 的"读不到 → 用声明值 → 试下一个候选"）：客户端建不起来是
 * {@code K8sClientFactory.clientFor} 按约定会抛的（换过主密钥、地址漂移、缺 update_time），
 * 单个候选出这种事只让它自己退回声明值，既不许把别的候选带走，也不许把非
 * {@link ClusterExhaustedException} 的异常丢给调用方。
 *
 * <p>两种"挑不出集群"分开钉：容量全满与注册表没配够是两件不同的事，运维翻的是不同的地方，
 * 文案与结构化字段都不许糊成一句。余量的来源（节点现读 / 声明值）也要写进那句话——
 * 同一串数字背后可能是三种不同的动作。
 *
 * <p>余量判定是尽力而为：真正的仲裁者是 K8s（放不下就 Pending 到超时）。这里不加分布式锁，
 * 锁住"算余量"不会让集群凭空多出资源，只会把一次快速失败变成一次串行等待。
 */
class ClusterPoolTest {

    private static K8sCluster cluster(String code, int priority, long declaredCpu, long declaredMem) {
        K8sCluster row = new K8sCluster();
        row.setConnCode(code);
        row.setDisplayName(code);
        row.setPriority(priority);
        row.setStatus("ACTIVE");
        row.setVerifyStatus("PASSED");
        row.setAllowedUses("AGENT_SANDBOX");
        row.setCapacityCpuMillis(declaredCpu);
        row.setCapacityMemoryMb(declaredMem);
        row.setUpdateTime(LocalDateTime.now());
        row.setDefaultNamespace("");
        row.setApiServerUrl("https://127.0.0.1:6443");
        return row;
    }

    /** 现读容量源：connCode -> 结果；查不到 = 读不到（返回 null）。 */
    private static NodeCapacityReader reader(Map<String, Allocatable> values) {
        return new NodeCapacityReader(null) {
            @Override
            public Allocatable read(KubernetesClient client, String connCode) {
                return values.get(connCode);
            }
        };
    }

    /**
     * 构造只给测试用的池：候选写死、容量写死、已占写死，不碰库也不碰集群。
     */
    private static ClusterPool pool(List<K8sCluster> candidates, Map<String, Allocatable> totals,
                                    ClusterPool.UsageProvider used) {
        return new ClusterPool(candidates, reader(totals), used);
    }

    /**
     * 构造走生产那条路径的池：候选由 {@code K8sClusterMapper} 出（mock，不连库），
     * {@code K8sClientFactory} 对 {@code brokenConnCodes} 里的集群按约定抛异常——
     * 这就是换了 {@code K8S_MASTER_KEY} 之后每个候选都会撞上的那种抛法。
     * 其余集群的 {@code clientFor} 返回 null，容量看注入的 reader。
     */
    private static ClusterPool productionPool(List<K8sCluster> rows, List<String> brokenConnCodes,
                                              Map<String, Allocatable> totals, ClusterPool.UsageProvider used) {
        K8sClusterMapper mapper = mock(K8sClusterMapper.class);
        when(mapper.selectList(any())).thenReturn(rows);
        return new ClusterPool(mapper, reader(totals), throwingFactory(brokenConnCodes), used);
    }

    private static K8sClientFactory throwingFactory(List<String> brokenConnCodes) {
        return new K8sClientFactory(null) {        // cipher 用不上：clientFor 整个被覆掉
            @Override
            public KubernetesClient clientFor(K8sCluster cluster) {
                if (brokenConnCodes.contains(cluster.getConnCode())) {
                    throw new IllegalStateException(
                        "集群 " + cluster.getConnCode() + " 的 kubeconfig 与入库时派生的地址不一致，请重新登记");
                }
                return null;
            }
        };
    }

    /** 挑不出集群时抛出来的那个异常；类型不对时断言当场红，不会让人去猜 ClassCastException。 */
    private static ClusterExhaustedException exhausted(ClusterPool pool) {
        Throwable thrown = catchThrowable(() -> pool.pick(SandboxProfile.DEV));
        assertThat(thrown).isInstanceOf(ClusterExhaustedException.class);
        return (ClusterExhaustedException) thrown;
    }

    private static final Allocatable NONE = new Allocatable(0L, 0L);

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void attachAppender() {
        logs.start();
        Logger logger = poolLogger();
        logger.addAppender(logs);
        logger.setAdditive(false);     // 降级那条现在是带栈的 warn，测试里只收进内存里的列表，别把裸跑输出刷满屏
    }

    @AfterEach
    void detachAppender() {
        Logger logger = poolLogger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger poolLogger() {
        return (Logger) LoggerFactory.getLogger(ClusterPool.class);
    }

    @Test
    void 按priority升序取第一个放得下的() {
        ClusterPool pool = pool(List.of(cluster("b", 200, 0, 0), cluster("a", 100, 0, 0)),
            Map.of("a", new Allocatable(500, 512),        // 一核都放不下
                   "b", new Allocatable(4000, 4096)),
            connCode -> NONE);

        ClusterPool.Picked picked = pool.pick(SandboxProfile.DEV);

        assertThat(picked.cluster().getConnCode()).isEqualTo("b");
        assertThat(picked.available().cpuMillis()).isEqualTo(4000L);
    }

    @Test
    void 读不到节点容量时退回声明容量而不是伪造() {
        ClusterPool pool = pool(List.of(cluster("a", 100, 2000, 2048)), Map.of(), connCode -> NONE);

        ClusterPool.Picked picked = pool.pick(SandboxProfile.DEV);

        assertThat(picked.available().memoryMb()).isEqualTo(2048L);
        assertThat(picked.available().cpuMillis()).isEqualTo(2000L);
    }

    @Test
    void 已占用的沙盒要从余量里扣掉() {
        ClusterPool pool = pool(List.of(cluster("a", 100, 0, 0)),
            Map.of("a", new Allocatable(2000, 2048)),
            connCode -> new Allocatable(1000, 1024));

        assertThat(pool.pick(SandboxProfile.DEV).available().cpuMillis()).isEqualTo(1000L);
    }

    @Test
    void 全部放不下时报错并给出每个候选的余量与差额() {
        ClusterPool pool = pool(List.of(cluster("a", 100, 0, 0), cluster("b", 200, 0, 0)),
            Map.of("a", new Allocatable(100, 1024), "b", new Allocatable(2000, 512)),
            connCode -> NONE);

        ClusterExhaustedException thrown = exhausted(pool);

        assertThat(thrown)
            .hasMessageContaining("集群池资源不足")
            .hasMessageContaining("a")
            .hasMessageContaining("900")      // a 差 900 毫核
            .hasMessageContaining("512")      // b 差 512 MB
            // 上面几条是子串，钉不住"每个候选都得上名单"：这条把两行完整文案钉死——
            // 池满时这句消息是运维唯一的线索，漏掉一个候选就没法判断该扩哪个集群
            .hasMessage("集群池资源不足：a 可用 100毫核/1024MB（节点现读），差 900毫核/0MB；"
                + "b 可用 2000毫核/512MB（节点现读），差 0毫核/512MB");

        // 消息是给人看的，Task 13 往 stop_reason 里写的是这些字段——它不该去反解那句中文
        assertThat(thrown.missingEligibleCluster()).isFalse();
        assertThat(thrown.rejections()).isEmpty();
        assertThat(thrown.shortfalls()).containsExactly(
            new ClusterExhaustedException.Shortfall("a", 100L, 1024L, 900L, 0L,
                ClusterExhaustedException.CapacitySource.NODE),
            new ClusterExhaustedException.Shortfall("b", 2000L, 512L, 0L, 512L,
                ClusterExhaustedException.CapacitySource.NODE));
    }

    @Test
    void 停用或未通过验证的集群根本不进候选() {
        K8sCluster disabled = cluster("a", 100, 8000, 8192);
        disabled.setStatus("DISABLED");
        K8sCluster unverified = cluster("b", 200, 8000, 8192);
        unverified.setVerifyStatus("FAILED");
        // 容量给足：这道门要钉的是"没资格"，不是"放不下"
        ClusterPool pool = new ClusterPool(List.of(disabled, unverified),
            reader(Map.of("a", new Allocatable(8000, 8192), "b", new Allocatable(8000, 8192))),
            connCode -> NONE);

        ClusterExhaustedException thrown = exhausted(pool);

        assertThat(thrown).hasMessage("集群池里没有可用集群：a 没启用（status=DISABLED）；"
            + "b 连通验证没过（verify_status=FAILED）");
        assertThat(thrown.shortfalls()).isEmpty();          // 一次容量都没试过，说"资源不足"就是误导
        assertThat(thrown.rejections()).containsExactly("a 没启用（status=DISABLED）",
            "b 连通验证没过（verify_status=FAILED）");
        assertThat(thrown.missingEligibleCluster()).isTrue();
    }

    @Test
    void 未允许AGENT_SANDBOX用途的集群不进候选() {
        K8sCluster wrongUse = cluster("a", 100, 8000, 8192);
        wrongUse.setAllowedUses("OTHER");
        ClusterPool pool = new ClusterPool(List.of(wrongUse), reader(Map.of("a", new Allocatable(8000, 8192))),
            connCode -> NONE);

        ClusterExhaustedException thrown = exhausted(pool);

        assertThat(thrown).hasMessage("集群池里没有可用集群：a 没开沙箱用途（allowed_uses=OTHER 里没 AGENT_SANDBOX）");
        assertThat(thrown.missingEligibleCluster()).isTrue();
    }

    @Test
    void allowed_uses是多值逗号分隔时也能匹配上() {
        K8sCluster multi = cluster("a", 100, 0, 0);
        multi.setAllowedUses("OTHER, AGENT_SANDBOX");
        ClusterPool pool = pool(List.of(multi), Map.of("a", new Allocatable(8000, 8192)), connCode -> NONE);

        assertThat(pool.pick(SandboxProfile.DEV).cluster().getConnCode()).isEqualTo("a");
    }

    @Test
    void 候选客户端建不起来时退回声明容量而不是让整轮挑选失败() {
        // a 的工厂抛 IllegalStateException（换主密钥后的现场），它声明容量 2000/2048 够 DEV 档
        ClusterPool pool = productionPool(List.of(cluster("a", 100, 2000, 2048), cluster("b", 200, 0, 0)),
            List.of("a"), Map.of("b", new Allocatable(8000, 8192)), connCode -> NONE);

        ClusterPool.Picked picked = pool.pick(SandboxProfile.DEV);     // 不许抛出去

        // 降级不是跳过：a 按自己的声明容量胜出，b 连试都不用试
        assertThat(picked.cluster().getConnCode()).isEqualTo("a");
        assertThat(picked.available().cpuMillis()).isEqualTo(2000L);
        assertThat(picked.available().memoryMb()).isEqualTo(2048L);

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("WARN");
            // 带集群名：多集群时"谁退回了声明容量"只有这句说得出（子串 "a" 到处都是，钉不住，
            // 所以看的是格式化参数——把 connCode 从 warn 里拿掉时 args 就不含独立的 "a"）
            assertThat(event.getArgumentArray()).contains("a");
            // 异常整个交给 SLF4J，栈才留得下来（只插 getMessage() 时这里会是 null，NPE 更是打成字面量 null）
            assertThat(event.getThrowableProxy()).isInstanceOf(ThrowableProxy.class);
        });
    }

    @Test
    void 一个候选建不起客户端时另一个集群照常胜出() {
        // a 建不起客户端、声明容量又是 0/0（本来就放不下），b 现读得到容量：该轮到 b
        ClusterPool pool = productionPool(List.of(cluster("a", 100, 0, 0), cluster("b", 200, 0, 0)),
            List.of("a"), Map.of("b", new Allocatable(8000, 8192)), connCode -> NONE);

        assertThat(pool.pick(SandboxProfile.DEV).cluster().getConnCode()).isEqualTo("b");
    }

    @Test
    void 建不起客户端又放不下时报的是集群池资源不足而不是工厂的异常() {
        ClusterPool pool = productionPool(List.of(cluster("a", 100, 0, 0)), List.of("a"), Map.of(),
            connCode -> NONE);

        ClusterExhaustedException thrown = exhausted(pool);     // 不是 IllegalStateException

        assertThat(thrown).hasMessage("集群池资源不足：a 可用 0毫核/0MB（声明值），差 1000毫核/1024MB");
        assertThat(thrown.shortfalls()).singleElement().satisfies(shortfall -> {
            assertThat(shortfall.connCode()).isEqualTo("a");
            assertThat(shortfall.capacitySource()).isEqualTo(ClusterExhaustedException.CapacitySource.DECLARED);
        });
    }

    @Test
    void 差额文案要写清余量是节点现读还是声明值() {
        // a 现读到 100毫核/1024MB，b 读不到容量、只能用行上声明的 300/256：两个数字来自两套口径
        ClusterPool pool = pool(List.of(cluster("a", 100, 0, 0), cluster("b", 200, 300, 256)),
            Map.of("a", new Allocatable(100, 1024)), connCode -> NONE);

        assertThat(exhausted(pool)).hasMessage(
            "集群池资源不足：a 可用 100毫核/1024MB（节点现读），差 900毫核/0MB；"
                + "b 可用 300毫核/256MB（声明值），差 700毫核/768MB");
    }

    @Test
    void 走库那条路径也要按priority升序试候选() {
        // mock 的 Mapper 不执行 SQL 的 orderByAsc，所以这条钉的是 pick 自己那次排序：
        // 库里给的是 b(200) 在前、两个都放得下，该选 priority 小的 a
        ClusterPool pool = productionPool(List.of(cluster("b", 200, 0, 0), cluster("a", 100, 0, 0)),
            List.of(), Map.of("a", new Allocatable(4000, 4096), "b", new Allocatable(8000, 8192)),
            connCode -> NONE);

        assertThat(pool.pick(SandboxProfile.DEV).cluster().getConnCode()).isEqualTo("a");
    }

    @Test
    void 库里一行都没有时说候选清单是空的而不是资源不足() {
        ClusterPool pool = productionPool(List.of(), List.of(), Map.of(), connCode -> NONE);

        ClusterExhaustedException thrown = exhausted(pool);

        assertThat(thrown).hasMessage("集群池里没有可用集群：候选清单是空的：库里没有 ACTIVE 且验证通过的集群行")
            .hasMessageNotContaining("集群池资源不足");
        assertThat(thrown.rejections()).isEmpty();      // 连行都没有，也就没有"谁被哪道门挡了"
    }
}
