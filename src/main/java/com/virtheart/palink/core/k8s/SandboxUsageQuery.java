package com.virtheart.palink.core.k8s;

import com.virtheart.palink.core.k8s.NodeCapacityReader.Allocatable;
import org.springframework.stereotype.Component;

/**
 * 某集群非终态沙盒占用的资源合计——"余量 = 容量 − 已占"里的第二项，不能省：
 * 省了就会一直以为集群空着，然后每次都在 K8s 那一侧撞到 Pending。
 *
 * <p><b>本任务先返回 0</b>，因为 cue_sandbox 还没建表。Task 8 把这里换成按 conn_code 对
 * cpu_millis/memory_mb 求和（只算非终态行）。先给一个零实现而不是等 Task 8 再加类，
 * 是为了让每一步都编译得过、Spring 上下文都起得来——中间态也能全绿。
 */
@Component
public class SandboxUsageQuery implements ClusterPool.UsageProvider {

    /**
     * @param connCode 集群业务码
     * @return 该集群非终态沙盒占用的资源
     */
    @Override
    public Allocatable used(String connCode) {
        return new Allocatable(0L, 0L);
    }
}
