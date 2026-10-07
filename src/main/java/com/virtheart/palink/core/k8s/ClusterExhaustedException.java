package com.virtheart.palink.core.k8s;

import java.util.List;

/**
 * 集群池全满。
 *
 * <p>消息里直接带上每个候选的余量与差额，运维不必再去翻日志。spec §6：这种失败不重试。
 */
public class ClusterExhaustedException extends RuntimeException {

    /**
     * @param shortfalls 每个候选的"可用多少、差多少"描述
     */
    public ClusterExhaustedException(List<String> shortfalls) {
        super("集群池资源不足：" + String.join("；", shortfalls));
    }
}
