package com.virtheart.palink.core.sandbox;

/**
 * 一个真实 Pod 的定位三元组。
 *
 * @param namespace 命名空间
 * @param podName   Pod 名
 * @param podUid    Pod UID；建成功之前是空串。对账时"同名但 uid 不同"必须认出来——
 *                  那意味着 Pod 被重建过（节点驱逐等），里面刚装的依赖已经没了
 */
public record SandboxHandle(String namespace, String podName, String podUid) {
}
