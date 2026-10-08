package com.virtheart.palink.core.sandbox;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;

import java.util.List;

/** 建 DEV 沙盒 Pod 的规格。单独成类是因为它是纯函数，能对着断言而不用起集群。 */
final class PodSpecFactory {

    /** 账本行没给 CPU 时的兜底，也是 DEV 档的配额（同值是有意的，见 {@link SandboxProfile}）。 */
    private static final int FALLBACK_CPU_MILLIS = SandboxProfile.DEV.cpuMillis();

    /** 账本行没给内存时的兜底，同上。 */
    private static final int FALLBACK_MEMORY_MB = SandboxProfile.DEV.memoryMb();

    /**
     * capabilities 全 drop。README "暴露面"一节把这一项与 {@code allowPrivilegeEscalation: false}
     * 一起点名交给 Task 12/13：成本是零，而"非 root"在 Pod 里只是起点不是边界——
     * 模型写的代码要能自己抬回 root（setuid、{@code CAP_SYS_ADMIN} 之类），这几位就白配了。
     */
    private static final List<String> DROP_ALL = List.of("ALL");

    private PodSpecFactory() {
    }

    /**
     * @param sandbox    账本行（提供 podName/namespace/image/资源）
     * @param properties 端口与命名空间等
     * @return 待提交的 Pod
     */
    static Pod devPod(com.virtheart.palink.entity.Sandbox sandbox, SandboxProperties properties) {
        // 账本上 cpu_millis / memory_mb 是 Integer（可空）。直接拼字符串会得到 "nullm"、"nullMi"，
        // Quantity 认它是非法值——要么当场炸在 API Server 那边，要么被某些校验放过成一个说不清的数。
        // 所以先过 cpuOrProfile/memoryOrProfile：缺值退回档位值，而不是退回 0
        // （0 的 Pod 会被 K8s 判成 BestEffort，节点有压力时最先驱逐的就是它）。
        Quantity cpu = new Quantity(cpuOrProfile(sandbox) + "m");
        Quantity memory = new Quantity(memoryOrProfile(sandbox) + "Mi");
        return new PodBuilder()
            .withNewMetadata()
                .withName(sandbox.getPodName())
                .withNamespace(sandbox.getNamespace())
                .addToLabels("app", "palink-sandbox")
                .addToLabels("palink.dev/agent-id", String.valueOf(sandbox.getAgentId()))
            .endMetadata()
            .withNewSpec()
                // 不钉节点架构：让 K8s 按 kubernetes.io/arch 自己调度（spec §3.1）
                .withRestartPolicy("Never")                    // 任务级容器，不做滚动重启
                // 一期只有 DEV 一档：SandboxProfile 上就这一个枚举值，账本行 profile 那列现在
                // 只可能是 "DEV"，所以这里直接取 DEV 的存活上限、不去解析那一列。
                // 真加第二档时要改的是"SandboxProfile.valueOf(sandbox.getProfile()) + 档位与镜像是否
                // 相配的准入校验"这一整套，而不是把这里的常量换成另一个常量——后者会做出
                // "行写着 SMALL、Pod 按 DEV 活 30 分钟"那种两张皮。
                .withActiveDeadlineSeconds(SandboxProfile.DEV.maxLifetimeSeconds())
                .withTerminationGracePeriodSeconds(0L)
                // 服务账号令牌不挂进沙箱：Pod 里跑的是模型写的代码，自动挂载等于白送一个 API 客户端
                .withAutomountServiceAccountToken(false)
                .addNewContainer()
                    .withName("sandbox")
                    .withImage(sandbox.getImage())
                    .withImagePullPolicy("IfNotPresent")       // 本机单架构镜像不推仓库也能起
                    .addNewPort().withContainerPort(properties.getAgentPort()).endPort()
                    .withNewResources()
                        .addToLimits("cpu", cpu)
                        .addToLimits("memory", memory)
                        .addToRequests("cpu", cpu)
                        .addToRequests("memory", memory)
                        // 临时存储：spec §3.1 的"2 Gi 临时存储"就是这一项。不声明的话它按 limits 的默认策略
                        // 落到节点可分配上，Pod 会被判为无限期占用，节点磁盘紧张时先被驱逐的就是沙箱
                        .addToLimits("ephemeral-storage", new Quantity("2Gi"))
                        .addToRequests("ephemeral-storage", new Quantity("2Gi"))
                    .endResources()
                    .withNewSecurityContext()
                        .withRunAsNonRoot(true)
                        .withRunAsUser(1000L)
                        .withRunAsGroup(1000L)
                        .withAllowPrivilegeEscalation(false)   // setuid 位与 capability 继承都不许把 uid 1000 抬回 root
                        .withNewCapabilities()
                            .addAllToDrop(DROP_ALL)
                        .endCapabilities()
                    .endSecurityContext()
                    .withNewReadinessProbe()
                        .withNewHttpGet().withPath("/healthz")
                        .withNewPort(properties.getAgentPort()).endHttpGet()
                        .withPeriodSeconds(2).withFailureThreshold(30).withInitialDelaySeconds(2)
                    .endReadinessProbe()
                .endContainer()
            .endSpec()
            .build();
    }

    /**
     * 账本行的 CPU 毫核，缺值或非正数退回档位值。
     *
     * @param sandbox 账本行
     * @return 毫核，永远 &gt; 0
     */
    private static int cpuOrProfile(com.virtheart.palink.entity.Sandbox sandbox) {
        Integer declared = sandbox.getCpuMillis();
        return declared == null || declared <= 0 ? FALLBACK_CPU_MILLIS : declared;
    }

    /**
     * 账本行的内存 MB，缺值或非正数退回档位值。
     *
     * @param sandbox 账本行
     * @return MB，永远 &gt; 0
     */
    private static int memoryOrProfile(com.virtheart.palink.entity.Sandbox sandbox) {
        Integer declared = sandbox.getMemoryMb();
        return declared == null || declared <= 0 ? FALLBACK_MEMORY_MB : declared;
    }
}
