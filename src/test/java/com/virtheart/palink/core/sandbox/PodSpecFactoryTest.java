package com.virtheart.palink.core.sandbox;

import com.virtheart.palink.entity.Sandbox;
import io.fabric8.kubernetes.api.model.Pod;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pod 规格的四个点都是"错了就白跑一轮"的地方：
 * readiness 探针没配则等就绪等的是容器起没起而不是 agent 能不能用；
 * activeDeadlineSeconds 没配则服务端崩了之后容器永远活着；
 * requests/limits 没配则配额算的是假的、K8s 也拦不住越界；
 * restartPolicy=Never 没配则 agent 退出会被kubelet 反复重启，把一次失败变成一只僵尸。
 */
class PodSpecFactoryTest {

    private static Sandbox sandbox() {
        Sandbox sandbox = new Sandbox();
        sandbox.setId(9L);
        sandbox.setAgentId(3L);
        sandbox.setNamespace("palink-sandbox");
        sandbox.setPodName("sbx-a3-s9");
        sandbox.setImage("palink-sandbox-dev:local");
        sandbox.setCpuMillis(1000);
        sandbox.setMemoryMb(1024);
        return sandbox;
    }

    @Test
    void 探针打的是agent的healthz() {
        Pod pod = PodSpecFactory.devPod(sandbox(), new SandboxProperties());

        assertThat(pod.getSpec().getContainers().get(0).getReadinessProbe().getHttpGet().getPath())
            .isEqualTo("/healthz");
        // getIntVal 而不是 getIntValue：fabric8 7.8.0 的 IntOrString 只有 getIntVal()/getStrVal()
        assertThat(pod.getSpec().getContainers().get(0).getReadinessProbe().getHttpGet()
            .getPort().getIntVal()).isEqualTo(8000);
    }

    @Test
    void 存活上限与档位一致() {
        Pod pod = PodSpecFactory.devPod(sandbox(), new SandboxProperties());

        assertThat(pod.getSpec().getActiveDeadlineSeconds())
            .isEqualTo(SandboxProfile.DEV.maxLifetimeSeconds());
    }

    @Test
    void requests与limits都带上且值一致() {
        Pod pod = PodSpecFactory.devPod(sandbox(), new SandboxProperties());

        assertThat(pod.getSpec().getContainers().get(0).getResources().getLimits())
            .containsEntry("cpu", new io.fabric8.kubernetes.api.model.Quantity("1000m"))
            .containsEntry("memory", new io.fabric8.kubernetes.api.model.Quantity("1024Mi"));
        assertThat(pod.getSpec().getContainers().get(0).getResources().getRequests())
            .isEqualTo(pod.getSpec().getContainers().get(0).getResources().getLimits());
        // 临时存储也是 request==limit：不然一次 pip 缓存风暴就能把整个节点顶到磁盘压力
        assertThat(pod.getSpec().getContainers().get(0).getResources().getLimits())
            .containsKey("ephemeral-storage");
    }

    @Test
    void 任务级容器不重启且带agent标签() {
        Pod pod = PodSpecFactory.devPod(sandbox(), new SandboxProperties());

        assertThat(pod.getSpec().getRestartPolicy()).isEqualTo("Never");
        assertThat(pod.getMetadata().getLabels()).containsEntry("palink.dev/agent-id", "3");
        // 令牌不自动挂、以镜像里的非 root 身份跑：这两条是"沙箱里跑的是模型写的代码"的直接后果
        assertThat(pod.getSpec().getAutomountServiceAccountToken()).isFalse();
        assertThat(pod.getSpec().getContainers().get(0).getSecurityContext().getRunAsNonRoot()).isTrue();
        assertThat(pod.getSpec().getContainers().get(0).getSecurityContext().getRunAsUser()).isEqualTo(1000L);
    }

    /**
     * 镜像取账本行而不是配置默认值：账本上写的那一份才是这个沙箱建起来时用的，
     * 换镜像（Task 10 的准入之后重定 tag）不许把已存在的沙箱悄悄换掉。
     * 宽限期 0 是有意的：回收器（Task 14）删 Pod 要立刻还配额，等 30 秒 SIGTERM 会让
     * 同一个 Agent 的下一次 acquire 白等一轮。不钉节点架构是 spec §3.1 的另一半。
     */
    @Test
    void 镜像取账本行宽限期为零且不钉节点架构() {
        Pod pod = PodSpecFactory.devPod(sandbox(), new SandboxProperties());

        assertThat(pod.getSpec().getContainers().get(0).getImage()).isEqualTo("palink-sandbox-dev:local");
        assertThat(pod.getSpec().getContainers().get(0).getImagePullPolicy()).isEqualTo("IfNotPresent");
        assertThat(pod.getSpec().getTerminationGracePeriodSeconds()).isZero();
        assertThat(pod.getSpec().getNodeSelector()).isEmpty();
        assertThat(pod.getSpec().getAffinity()).isNull();
    }
}
