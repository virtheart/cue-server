package com.virtheart.palink.core.k8s;

import com.virtheart.palink.core.sandbox.SandboxStates;
import com.virtheart.palink.mapper.SandboxMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 某集群非终态沙盒占用的资源合计——"余量 = 容量 − 已占"里的第二项，不能省：
 * 省了就会一直以为集群空着，然后每次都到 K8s 那一侧撞 Pending。
 *
 * <p>求和条件用生成列 active_flag = 1，与 {@code uk_agent_active} 同一判据；
 * {@link SandboxStates} 的集合与生成列表达式必须一致（由 SandboxStatesTest 钉）。
 */
@Component
@RequiredArgsConstructor
public class SandboxUsageQuery implements ClusterPool.UsageProvider {

    private final SandboxMapper sandboxMapper;

    /**
     * @param connCode 集群业务码
     * @return 该集群非终态沙盒占用的资源
     */
    @Override
    public NodeCapacityReader.Allocatable used(String connCode) {
        SandboxMapper.UsageRow row = sandboxMapper.sumActiveUsage(connCode);
        return new NodeCapacityReader.Allocatable(row.cpuMillis(), row.memoryMb());
    }
}
