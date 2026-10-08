package com.virtheart.palink.core.k8s;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.mapper.K8sClusterMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 集群行按业务码读。
 *
 * <p>单独一个类是因为两处都要它（沙盒账本按 conn_code 存，执行时要还原成集群行），
 * 而"查不到怎么办"必须是同一个答案：抛，不返回 null 让调用方各自猜。
 *
 * <p>查询<b>不裁剪列</b>，这不是省事而是必需：{@code K8sClientFactory.clientFor} 拿
 * {@code update_time} 当客户端缓存键（Task 5 的 Ruling 22：缺它就当场拒绝，因为版本无从判断），
 * 并用 {@code default_namespace} 与两个超时列建客户端。任何"只取我要的那几列"的改成投影，
 * 都会把这条路径变成运行时异常——投影一次也别加。
 */
@Component
@RequiredArgsConstructor
public class K8sClusterReader {

    private final K8sClusterMapper clusterMapper;

    /**
     * @param connCode 业务码
     * @return 集群行（整行，含 update_time）
     * @throws IllegalStateException 不存在（沙盒行指向了一个没登记过的集群）
     */
    public K8sCluster require(String connCode) {
        K8sCluster row = clusterMapper.selectOne(Wrappers.<K8sCluster>lambdaQuery()
            .eq(K8sCluster::getConnCode, connCode));
        if (row == null) {
            throw new IllegalStateException("集群 " + connCode + " 不在 cue_k8s_cluster 里");
        }
        return row;
    }
}
