package com.virtheart.palink.core.k8s;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.k8s.ClusterExhaustedException.CapacitySource;
import com.virtheart.palink.core.k8s.ClusterExhaustedException.Shortfall;
import com.virtheart.palink.core.sandbox.SandboxProfile;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.mapper.K8sClusterMapper;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 沙箱池：算出"哪个集群放得下这个档位"。
 *
 * <p>候选口径照 spec §2.3：ACTIVE + PASSED + 未逻辑删除 + allowed_uses 含 AGENT_SANDBOX，
 * 按 priority 升序。余量 = 现读节点容量（读不到退回声明值）− 本集群非终态沙盒已占的量。
 *
 * <p>spec §2.3 的"读不到 → 用声明值 → 试下一个候选"是一条不许断链的降级链：单个候选出任何事
 * （客户端建不起来、RBAC 不给 list nodes）都只让它自己退回声明值，不许把别的集群一起带走，
 * 也不许把非 {@link ClusterExhaustedException} 的异常丢给调用方。
 *
 * <p>生产构造走库（{@code K8sClusterMapper} 出候选，已占那一项由 {@link UsageProvider} 提供，
 * 真实实现 {@code SandboxUsageQuery} 对 cue_sandbox 的 active_flag = 1 求和），
 * 测试构造只喂候选、容量与已占三个源——挑选逻辑必须能脱离数据库测。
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

    /** 某集群非终态沙盒已占用的资源。真实实现是 {@code SandboxUsageQuery}：对 cue_sandbox 按 active_flag = 1 求和。 */
    @FunctionalInterface
    public interface UsageProvider {

        /**
         * @param connCode 集群业务码
         * @return 该集群已被非终态沙盒占掉的量（不能返回 null，{@link #capacity} 直接拿它做减法）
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
     * @throws ClusterExhaustedException 全部放不下（{@code shortfalls()}）或压根没有有资格的集群
     *         （{@code rejections()}）；两种成因的文案与字段都不一样，别拿一句糊过去
     */
    public Picked pick(SandboxProfile profile) {
        CandidateScan scan = scan();
        if (scan.candidates().isEmpty()) {
            throw ClusterExhaustedException.withoutEligibleCluster(scan.rejections());
        }
        UsageProvider usage = fixedUsage != null ? fixedUsage : usageProvider;

        List<Shortfall> shortfalls = new ArrayList<>();
        for (K8sCluster cluster : scan.candidates()) {
            Capacity capacity = capacity(cluster, usage);
            NodeCapacityReader.Allocatable available = capacity.available();
            if (available.fits(profile.cpuMillis(), profile.memoryMb())) {
                log.debug("选中集群 {}，余量 {}毫核/{}MB（{}）", cluster.getConnCode(),
                    available.cpuMillis(), available.memoryMb(), capacity.source().label());
                return new Picked(cluster, available);
            }
            shortfalls.add(shortfall(cluster, capacity, profile));
        }
        throw new ClusterExhaustedException(shortfalls);
    }

    /**
     * 一次扫描的两半：能试的候选，与被资格门挡掉的那些行的说法。
     *
     * @param candidates 有资格进池、按 priority 升序的行
     * @param rejections 被挡掉的行各是哪道门（{@link #rejectionOf}）
     */
    private record CandidateScan(List<K8sCluster> candidates, List<String> rejections) {
    }

    /**
     * 读候选行、分成"能试的"与"被挡的"。
     *
     * <p>被挡的为什么现在才分：候选非空时这句理由没人看（全满的线索是每候选的余量），
     * 空池时它是运维唯一能对着注册表核的信息。与其让 {@code pick} 带着一个"要不要收集理由"的开关，
     * 不如一次扫完——反正这两半本来就是同一次过滤的两面。
     *
     * @return 扫出来的候选与挡掉的理由
     */
    private CandidateScan scan() {
        List<K8sCluster> candidates = new ArrayList<>();
        List<String> rejections = new ArrayList<>();
        for (K8sCluster row : rowsInPriorityOrder()) {
            if (eligible(row)) {
                candidates.add(row);
            }
            else {
                rejections.add(rejectionOf(row));
            }
        }
        return new CandidateScan(candidates, rejections);
    }

    /**
     * 本次挑选要扫的行（未过资格过滤），顺序是 spec §2.3 的 priority 升序。
     *
     * <p>走库的那批除了 SQL 里的 {@code orderByAsc}，<b>在内存里再排一遍</b>：那句 ORDER BY 是
     * 一个没人测的承诺（mock 出来的 Mapper 不执行 SQL），删掉它单测照样全绿、生产却会先试 priority 大的
     * 集群；排在这儿，升序就是 {@code pick} 自己的不变式。{@code List.sort} 稳定，priority 相同的行
     * 保持库里的次序不动。测试构造注入的那批保持给定顺序——它的契约写的是"给什么顺序就按什么顺序试"。
     *
     * <p>查询是不裁剪列的普通 selectList：{@code K8sClientFactory} 要用 update_time 做缓存键、
     * 用超时与命名空间建客户端，投影少了直接炸；未逻辑删除的行由 {@code @TableLogic} 挡掉。
     * 用途过滤不在 SQL 里做而交给 {@link #allowsSandbox}：allowed_uses 是逗号分隔的多值，
     * {@code LIKE '%AGENT_SANDBOX%'} 会把 "AGENT_SANDBOX_X" 这种也算进来。
     *
     * @return 待扫描的行
     */
    private List<K8sCluster> rowsInPriorityOrder() {
        if (fixedCandidates != null) {
            return fixedCandidates;
        }
        List<K8sCluster> rows = new ArrayList<>(clusterMapper.selectList(
            Wrappers.<K8sCluster>lambdaQuery()
                .eq(K8sCluster::getStatus, STATUS_ACTIVE)
                .eq(K8sCluster::getVerifyStatus, VERIFY_PASSED)
                .orderByAsc(K8sCluster::getPriority)));
        // null priority 排最后：库里是 NOT NULL DEFAULT 100，这里只是不让一条脏行把整轮挑选炸掉
        rows.sort(Comparator.comparing(K8sCluster::getPriority, Comparator.nullsLast(Comparator.naturalOrder())));
        return rows;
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
     * 被挡掉的原因要说清是哪道门：写成"资源不足"会把运维引去看水位，而问题是这行没启用、没验证、
     * 或没开沙箱用途。
     *
     * @param row 没过资格判定的行
     * @return 一条运维能直接对着注册表核的说法
     */
    private static String rejectionOf(K8sCluster row) {
        if (!STATUS_ACTIVE.equals(row.getStatus())) {
            return "%s 没启用（status=%s）".formatted(row.getConnCode(), row.getStatus());
        }
        if (!VERIFY_PASSED.equals(row.getVerifyStatus())) {
            return "%s 连通验证没过（verify_status=%s）".formatted(row.getConnCode(), row.getVerifyStatus());
        }
        return "%s 没开沙箱用途（allowed_uses=%s 里没 AGENT_SANDBOX）"
            .formatted(row.getConnCode(), row.getAllowedUses());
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

    /**
     * 一个候选的余量加上"这个数是从哪来的"。
     *
     * @param available 扣掉已占之后的可用量
     * @param source    容量来源：现读节点 allocatable 还是行上的声明值
     */
    private record Capacity(NodeCapacityReader.Allocatable available, CapacitySource source) {
    }

    /**
     * @param cluster 候选行
     * @param usage   已占来源
     * @return 该候选当前的余量及其容量来源
     */
    private Capacity capacity(K8sCluster cluster, UsageProvider usage) {
        NodeCapacityReader.Allocatable declared = new NodeCapacityReader.Allocatable(
            cluster.getCapacityCpuMillis(), cluster.getCapacityMemoryMb());
        NodeCapacityReader.Allocatable total = readTotal(cluster);
        return new Capacity((total != null ? total : declared).minus(usage.used(cluster.getConnCode())),
            total != null ? CapacitySource.NODE : CapacitySource.DECLARED);
    }

    /**
     * 现读该集群的节点容量。
     *
     * <p>没有客户端工厂（测试构造）时也要问 {@code capacityReader}：注入的容量源看的是 connCode，
     * 不看客户端。
     *
     * <p>{@code clientFor} 是按约定会抛的：缺 update_time 抛 IllegalArgumentException、地址漂移抛
     * IllegalStateException、解密切文抛 CipherFailure——换过 {@code K8S_MASTER_KEY} 时每个候选都炸。
     * 那些异常不许穿出 {@code pick}：一个候选建不起客户端只是<b>这一个</b>候选读不到容量，
     * 按 spec §2.3 退回声明值继续试，日志留下集群名与原因。
     *
     * @param cluster 候选行
     * @return 现读到的容量，读不到为 null
     */
    private NodeCapacityReader.Allocatable readTotal(K8sCluster cluster) {
        KubernetesClient client;
        try {
            client = clientFactory != null ? clientFactory.clientFor(cluster) : null;
        }
        catch (RuntimeException ex) {
            log.warn("建不起集群 {} 的客户端，该集群按声明容量算余量：{}", cluster.getConnCode(), ex.toString(), ex);
            return null;
        }
        return capacityReader.read(client, cluster.getConnCode());
    }

    /**
     * @param cluster  候选行
     * @param capacity 该候选的余量与来源
     * @param profile  档位
     * @return 一条结构化差额（负数按 0 计：放得下的那一项不该写成"差 -1000 毫核"）
     */
    private static Shortfall shortfall(K8sCluster cluster, Capacity capacity, SandboxProfile profile) {
        NodeCapacityReader.Allocatable available = capacity.available();
        return new Shortfall(cluster.getConnCode(), available.cpuMillis(), available.memoryMb(),
            Math.max(profile.cpuMillis() - available.cpuMillis(), 0L),
            Math.max(profile.memoryMb() - available.memoryMb(), 0L), capacity.source());
    }
}
