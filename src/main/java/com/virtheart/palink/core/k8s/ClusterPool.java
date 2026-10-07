package com.virtheart.palink.core.k8s;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.sandbox.SandboxProfile;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.mapper.K8sClusterMapper;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 沙箱池：算出"哪个集群放得下这个档位"。
 *
 * <p>候选口径照 spec §2.3：ACTIVE + PASSED + 未逻辑删除 + allowed_uses 含 AGENT_SANDBOX，
 * 按 priority 升序。余量 = 现读节点容量（读不到退回声明值）− 本集群非终态沙盒已占的量。
 *
 * <p>生产构造走库（{@code K8sClusterMapper} 出候选，已占那一项由 {@link UsageProvider} 提供，
 * Task 8 换成对 cue_sandbox 的求和），测试构造只喂候选、容量与已占三个源——挑选逻辑必须能脱离数据库测。
 */
@Slf4j
@Component
public class ClusterPool {

    /** 进沙箱池需要的用途标记。 */
    public static final String USE_AGENT_SANDBOX = "AGENT_SANDBOX";

    /** 只有启用中的集群进候选（cue_k8s_cluster.status）。 */
    private static final String STATUS_ACTIVE = "ACTIVE";

    /** 只有连通验证通过的集群进候选（cue_k8s_cluster.verify_status）。 */
    private static final String VERIFY_PASSED = "PASSED";

    /** 候选来源：null 表示走库。 */
    private final K8sClusterMapper clusterMapper;

    private final NodeCapacityReader capacityReader;

    private final K8sClientFactory clientFactory;

    private final List<K8sCluster> fixedCandidates;

    /** 测试注入的已占源；生产为 null，改用 {@link #usageProvider}。 */
    private final UsageProvider fixedUsage;

    /** 已占来源：生产走注入的 bean，测试走 lambda。 */
    private final UsageProvider usageProvider;

    @Autowired
    public ClusterPool(K8sClusterMapper clusterMapper, NodeCapacityReader capacityReader,
                       K8sClientFactory clientFactory, UsageProvider usageProvider) {
        this.clusterMapper = clusterMapper;
        this.capacityReader = capacityReader;
        this.clientFactory = clientFactory;
        this.usageProvider = usageProvider;
        this.fixedCandidates = null;
        this.fixedUsage = null;
    }

    /**
     * 测试构造：候选、容量源、已占源全部注入，不碰库也不碰集群。
     *
     * @param candidates 候选集群行（给什么顺序就按什么顺序试）
     * @param capacityReader 容量源（用匿名子类覆写 read）
     * @param usage 已占源
     */
    ClusterPool(List<K8sCluster> candidates, NodeCapacityReader capacityReader, UsageProvider usage) {
        this.clusterMapper = null;
        this.clientFactory = null;
        this.capacityReader = capacityReader;
        this.usageProvider = null;
        this.fixedCandidates = candidates;
        this.fixedUsage = usage;
    }

    /** 某集群非终态沙盒已占用的资源。真实实现见 {@code SandboxUsageQuery}（Task 8）。 */
    @FunctionalInterface
    public interface UsageProvider {

        /**
         * @param connCode 集群业务码
         * @return 该集群已被非终态沙盒占掉的量（不能返回 null，{@link #available} 直接拿它做减法）
         */
        NodeCapacityReader.Allocatable used(String connCode);
    }

    /**
     * 胜出集群。
     *
     * @param cluster   选中的集群行
     * @param available 选它时算出的可用余量
     */
    public record Picked(K8sCluster cluster, NodeCapacityReader.Allocatable available) {
    }

    /**
     * 挑一个放得下的集群。
     *
     * @param profile 档位
     * @return 胜出集群与当时的余量
     * @throws ClusterExhaustedException 全部放不下；消息里带每个候选的余量与差额
     */
    public Picked pick(SandboxProfile profile) {
        List<K8sCluster> candidates = loadCandidates();
        UsageProvider usage = fixedUsage != null ? fixedUsage : usageProvider;

        List<String> shortfalls = new ArrayList<>();
        for (K8sCluster cluster : candidates) {
            NodeCapacityReader.Allocatable available = available(cluster, usage);
            if (available.fits(profile.cpuMillis(), profile.memoryMb())) {
                log.debug("选中集群 {}，余量 {}毫核/{}MB", cluster.getConnCode(),
                    available.cpuMillis(), available.memoryMb());
                return new Picked(cluster, available);
            }
            shortfalls.add(describe(cluster, available, profile));
        }
        throw new ClusterExhaustedException(shortfalls);
    }

    /**
     * 候选清单：库里按 status/verify_status/priority 过滤排序，进池资格 {@link #eligible} 两条路径都再过一遍。
     *
     * <p>用途过滤必须在内存里做而不是 SQL 里 LIKE：allowed_uses 是逗号分隔的多值，
     * LIKE '%AGENT_SANDBOX%' 会把 "AGENT_SANDBOX_X" 这种也算进来。
     *
     * @return 有资格进沙箱池的候选行；库里取的那批已按 priority 升序，注入的那批保持给定顺序
     */
    private List<K8sCluster> loadCandidates() {
        List<K8sCluster> rows = fixedCandidates != null ? fixedCandidates : queryActiveRows();
        return rows.stream().filter(ClusterPool::eligible).toList();
    }

    /**
     * 走库的候选查询：普通 selectList，不裁剪列——{@code K8sClientFactory} 要用 update_time 做缓存键、
     * 用超时与命名空间建客户端，投影少了就直接炸。未逻辑删除的行由 {@code @TableLogic} 挡掉。
     *
     * @return status=ACTIVE 且 verify_status=PASSED 的行，按 priority 升序
     */
    private List<K8sCluster> queryActiveRows() {
        return clusterMapper.selectList(
            Wrappers.<K8sCluster>lambdaQuery()
                .eq(K8sCluster::getStatus, STATUS_ACTIVE)
                .eq(K8sCluster::getVerifyStatus, VERIFY_PASSED)
                .orderByAsc(K8sCluster::getPriority));
    }

    /**
     * 进不进候选的口径。测试构造喂的是没过库过滤的行，所以这道判定两条路径都要过——
     * 不能只信 SQL：选中的集群是要真放沙盒进去的，漏一条 DISABLED 就是往停用的集群里塞 Pod。
     *
     * @param row 候选行
     * @return 该集群是否有资格接沙盒
     */
    private static boolean eligible(K8sCluster row) {
        return STATUS_ACTIVE.equals(row.getStatus()) && VERIFY_PASSED.equals(row.getVerifyStatus())
            && allowsSandbox(row.getAllowedUses());
    }

    /**
     * @param allowedUses 逗号分隔的用途串
     * @return 是否含 AGENT_SANDBOX
     */
    static boolean allowsSandbox(String allowedUses) {
        if (allowedUses == null || allowedUses.isBlank()) {
            return false;
        }
        for (String use : allowedUses.split(",")) {
            if (USE_AGENT_SANDBOX.equals(use.trim())) {
                return true;
            }
        }
        return false;
    }

    private NodeCapacityReader.Allocatable available(K8sCluster cluster, UsageProvider usage) {
        NodeCapacityReader.Allocatable declared = new NodeCapacityReader.Allocatable(
            cluster.getCapacityCpuMillis(), cluster.getCapacityMemoryMb());
        NodeCapacityReader.Allocatable total = readTotal(cluster);
        NodeCapacityReader.Allocatable base = total != null ? total : declared;
        return base.minus(usage.used(cluster.getConnCode()));
    }

    /**
     * 现读该集群的节点容量。
     *
     * <p>没有客户端工厂（测试构造）时也要问 {@code capacityReader}：注入的容量源看的是 connCode，
     * 不看客户端。真到了生产路径上工厂为 null，read 会因客户端为空返回 null，落回声明值——不炸。
     *
     * @param cluster 候选行
     * @return 现读到的容量，读不到为 null
     */
    private NodeCapacityReader.Allocatable readTotal(K8sCluster cluster) {
        KubernetesClient client = clientFactory != null ? clientFactory.clientFor(cluster) : null;
        return capacityReader.read(client, cluster.getConnCode());
    }

    private static String describe(K8sCluster cluster, NodeCapacityReader.Allocatable available,
                                   SandboxProfile profile) {
        long cpuGap = profile.cpuMillis() - available.cpuMillis();
        long memGap = profile.memoryMb() - available.memoryMb();
        return "%s 可用 %d毫核/%dMB，差 %d毫核/%dMB".formatted(cluster.getConnCode(),
            available.cpuMillis(), available.memoryMb(), Math.max(cpuGap, 0), Math.max(memGap, 0));
    }
}
