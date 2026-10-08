package com.virtheart.palink.core.sandbox;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;

/** 建 DEV 沙盒 Pod 的规格。单独成类是因为它是纯函数，能对着断言而不用起集群。 */
final class PodSpecFactory {

    private PodSpecFactory() {
    }

    /**
     * @param sandbox    账本行（提供 podName/namespace/image/资源）
     * @param properties 端口与命名空间等
     * @return 待提交的 Pod
     */
    static Pod devPod(com.virtheart.palink.entity.Sandbox sandbox, SandboxProperties properties) {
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
                        .addToLimits("cpu", new io.fabric8.kubernetes.api.model.Quantity(
                            String.valueOf(sandbox.getCpuMillis()) + "m"))
                        .addToLimits("memory", new io.fabric8.kubernetes.api.model.Quantity(
                            sandbox.getMemoryMb() + "Mi"))
                        .addToRequests("cpu", new io.fabric8.kubernetes.api.model.Quantity(
                            String.valueOf(sandbox.getCpuMillis()) + "m"))
                        .addToRequests("memory", new io.fabric8.kubernetes.api.model.Quantity(
                            sandbox.getMemoryMb() + "Mi"))
                        // 临时存储：spec §3.1 的"2 Gi 临时存储"就是这一项。不声明的话它按 limits 的默认策略
                        // 落到节点可分配上，Pod 会被判为无限期占用，节点磁盘紧张时先被驱逐的就是沙箱
                        .addToLimits("ephemeral-storage", new io.fabric8.kubernetes.api.model.Quantity("2Gi"))
                        .addToRequests("ephemeral-storage", new io.fabric8.kubernetes.api.model.Quantity("2Gi"))
                    .endResources()
                    .withNewSecurityContext()
                        .withRunAsNonRoot(true)
                        .withRunAsUser(1000L)
                        .withRunAsGroup(1000L)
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
}
