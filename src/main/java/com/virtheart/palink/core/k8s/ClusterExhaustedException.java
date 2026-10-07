package com.virtheart.palink.core.k8s;

import java.util.List;

/**
 * 挑不到能接这个档位的集群。
 *
 * <p>消息里直接带上每个候选的余量与差额，运维不必再去翻日志。spec §6：这种失败不重试。
 *
 * <p>两种成因分开说，因为它们要运维做的事不一样：
 * <ul>
 *   <li>容量全满 → {@code 集群池资源不足：…}，{@link #shortfalls()} 有内容。</li>
 *   <li>池里压根没有有资格的集群（停用 / 未通过连通验证 / 没开 AGENT_SANDBOX 用途 / 一行都没有）
 *       → {@code 集群池里没有可用集群：…}，{@link #rejections()} 有内容。
 *       这是注册表问题，写成"资源不足"会把人引去看水位。</li>
 * </ul>
 */
public class ClusterExhaustedException extends RuntimeException {

    /** 容量全满那句的头。 */
    private static final String CAPACITY_HEAD = "集群池资源不足：";

    /** 没有可用集群那句的头。 */
    private static final String NO_CLUSTER_HEAD = "集群池里没有可用集群：";

    /**
     * 余量是按哪个口径算出来的。三个动作对应这一个数字，不写来源运维就分不出该找谁：
     * 现读到的是集群真实水位，声明值是行上兜底配的。
     */
    public enum CapacitySource {

        /** 现读到的节点 allocatable 之和。 */
        NODE("节点现读"),

        /** 读不到节点容量，用了 {@code cue_k8s_cluster.capacity_*} 的声明值。 */
        DECLARED("声明值");

        private final String label;

        CapacitySource(String label) {
            this.label = label;
        }

        /**
         * @return 给运维看的中文标签（消息里括号内那三个字）
         */
        public String label() {
            return label;
        }
    }

    /**
     * 一个放不下这个档位的候选。
     *
     * <p>字段是给 Task 13 落 {@code stop_reason} 用的——那里要按候选写余量与差额，
     * 不该去反解这句拼好的中文消息。
     *
     * @param connCode           候选集群业务码
     * @param availableCpuMillis 当时算出的可用毫核（超卖时为负）
     * @param availableMemoryMb  当时算出的可用 MB
     * @param gapCpuMillis       还差的毫核（够则为 0，不写负数）
     * @param gapMemoryMb        还差的 MB
     * @param capacitySource     可用量来自现读还是声明值
     */
    public record Shortfall(String connCode, long availableCpuMillis, long availableMemoryMb,
                            long gapCpuMillis, long gapMemoryMb, CapacitySource capacitySource) {

        /**
         * @return 运维看的那一段（消息由这些片段拼成，与字段同源，不会两处说法不一致）
         */
        public String text() {
            return "%s 可用 %d毫核/%dMB（%s），差 %d毫核/%dMB".formatted(connCode,
                availableCpuMillis, availableMemoryMb, capacitySource.label(), gapCpuMillis, gapMemoryMb);
        }
    }

    private final List<Shortfall> shortfalls;

    private final List<String> rejections;

    /**
     * 候选都放不下的情况。
     *
     * @param shortfalls 每个候选的余量与差额（结构化，见 {@link Shortfall}）
     */
    public ClusterExhaustedException(List<Shortfall> shortfalls) {
        this(shortfalls, List.of());
    }

    /**
     * 一个有资格的候选都没有：注册表问题，不是容量问题。
     *
     * @param rejections 被哪道门挡掉的说明，一条一个集群
     * @return 带"没有可用集群"文案的异常
     */
    public static ClusterExhaustedException withoutEligibleCluster(List<String> rejections) {
        return new ClusterExhaustedException(List.of(), rejections);
    }

    private ClusterExhaustedException(List<Shortfall> shortfalls, List<String> rejections) {
        super(buildMessage(shortfalls, rejections));
        this.shortfalls = List.copyOf(shortfalls);
        this.rejections = List.copyOf(rejections);
    }

    private static String buildMessage(List<Shortfall> shortfalls, List<String> rejections) {
        if (!shortfalls.isEmpty()) {
            return CAPACITY_HEAD + String.join("；", shortfalls.stream().map(Shortfall::text).toList());
        }
        String why = rejections.isEmpty()
            ? "候选清单是空的：库里没有 ACTIVE 且验证通过的集群行"
            : String.join("；", rejections);
        return NO_CLUSTER_HEAD + why;
    }

    /**
     * @return 每个候选的余量与差额；没有可用集群时为空列表
     */
    public List<Shortfall> shortfalls() {
        return shortfalls;
    }

    /**
     * @return 被资格门挡掉的集群怎么说；容量全满时为空列表
     */
    public List<String> rejections() {
        return rejections;
    }

    /**
     * 区分两种成因，省得调用方去猜空列表是什么意思。
     *
     * @return true 表示压根没试过容量（注册表问题），false 表示试过、全放不下
     */
    public boolean missingEligibleCluster() {
        return shortfalls.isEmpty();
    }
}
