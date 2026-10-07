package com.virtheart.palink.core.k8s;

import com.virtheart.palink.core.k8s.NodeCapacityReader.Allocatable;
import com.virtheart.palink.core.sandbox.SandboxProfile;
import com.virtheart.palink.entity.K8sCluster;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 选集群的口径（spec §2.3）：按 priority 升序、跳过余量不足的、读不到节点容量才退回声明值、
 * 全不足时报"集群池资源不足"并给出每个候选的余量与差额。
 *
 * <p>"读不到节点容量退回声明容量"这条要单独钉，因为它是唯一会让"我们以为放得下、K8s 说放不下"
 * 发生的分支——不许伪造节点容量，也不许在能读到节点容量时偷偷用声明值。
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

    private static final Allocatable NONE = new Allocatable(0L, 0L);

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

        assertThatThrownBy(() -> pool.pick(SandboxProfile.DEV))
            .isInstanceOf(ClusterExhaustedException.class)
            .hasMessageContaining("集群池资源不足")
            .hasMessageContaining("a")
            .hasMessageContaining("900")      // a 差 900 毫核
            .hasMessageContaining("512")      // b 差 512 MB
            // 上面几条是子串，钉不住"每个候选都得上名单"：这条把两行完整文案钉死——
            // 池满时这句消息是运维唯一的线索，漏掉一个候选就没法判断该扩哪个集群
            .hasMessage("集群池资源不足：a 可用 100毫核/1024MB，差 900毫核/0MB；"
                + "b 可用 2000毫核/512MB，差 0毫核/512MB");
    }

    @Test
    void 停用或未通过验证的集群根本不进候选() {
        K8sCluster disabled = cluster("a", 100, 8000, 8192);
        disabled.setStatus("DISABLED");
        ClusterPool pool = new ClusterPool(List.of(disabled), reader(Map.of("a", new Allocatable(8000, 8192))),
            connCode -> NONE);

        assertThatThrownBy(() -> pool.pick(SandboxProfile.DEV)).isInstanceOf(ClusterExhaustedException.class);
    }

    @Test
    void 未允许AGENT_SANDBOX用途的集群不进候选() {
        K8sCluster wrongUse = cluster("a", 100, 8000, 8192);
        wrongUse.setAllowedUses("OTHER");
        ClusterPool pool = new ClusterPool(List.of(wrongUse), reader(Map.of("a", new Allocatable(8000, 8192))),
            connCode -> NONE);

        assertThatThrownBy(() -> pool.pick(SandboxProfile.DEV)).isInstanceOf(ClusterExhaustedException.class);
    }

    @Test
    void allowed_uses是多值逗号分隔时也能匹配上() {
        K8sCluster multi = cluster("a", 100, 0, 0);
        multi.setAllowedUses("OTHER, AGENT_SANDBOX");
        ClusterPool pool = pool(List.of(multi), Map.of("a", new Allocatable(8000, 8192)), connCode -> NONE);

        assertThat(pool.pick(SandboxProfile.DEV).cluster().getConnCode()).isEqualTo("a");
    }
}
