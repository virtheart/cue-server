package com.virtheart.palink.core.sandbox;

import com.virtheart.palink.core.k8s.K8sClusterReader;
import com.virtheart.palink.entity.K8sCluster;
import org.springframework.stereotype.Component;

/**
 * 按业务码取集群行；查不到就抛——沙盒行里的 conn_code 指向一个不存在的集群是数据问题，不是运行时抖动。
 *
 * <p>本类只做一件事：把 {@link SandboxLifecycle.ClusterLookup} 这个口子接到 {@link K8sClusterReader} 上。
 * 存在的理由是"按 conn_code 还原集群行"这一份不能既写在生命周期里又写在选池里（两份查询迟早漂移，
 * 而漂移的表现是"沙盒起不来"这种最难查的故障）。
 */
@Component
public class ClusterReader implements SandboxLifecycle.ClusterLookup {

    private final K8sClusterReader reader;

    public ClusterReader(K8sClusterReader reader) {
        this.reader = reader;
    }

    /**
     * @param connCode 集群业务码
     * @return 集群行
     * @throws IllegalStateException 没有这一行
     */
    @Override
    public K8sCluster byConnCode(String connCode) {
        return reader.require(connCode);
    }
}
