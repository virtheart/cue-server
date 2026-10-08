package com.virtheart.palink.core.sandbox;

import com.virtheart.palink.entity.K8sCluster;

import java.util.List;

/**
 * 沙盒执行面的口子：建/等/删 Pod，加四次 HTTP 调用。
 *
 * <p>存在的理由是让生命周期（Task 13）与工具面（Task 15）能对着假实现测状态机与返回结构，
 * 不必每次起真容器。真实现只有 {@link Fabric8SandboxGateway} 一个。
 */
public interface SandboxGateway {

    /**
     * 建 Pod（不等就绪）。
     *
     * @param cluster 目标集群
     * @param sandbox 账本行，提供 podName/namespace/image/资源
     * @return 建出来的 handle，podUid 已填
     */
    SandboxHandle createPod(K8sCluster cluster, com.virtheart.palink.entity.Sandbox sandbox);

    /**
     * 等 Pod ready 且容器里的 /healthz 通。
     *
     * @param cluster        目标集群
     * @param handle         Pod 定位
     * @param timeoutSeconds 等待上限
     * @throws SandboxUnavailableException 超时或 healthz 一直不通
     */
    void waitReady(K8sCluster cluster, SandboxHandle handle, long timeoutSeconds);

    /**
     * 删 Pod。不存在不算错（幂等）。
     *
     * @param cluster 目标集群
     * @param handle  Pod 定位
     */
    void deletePod(K8sCluster cluster, SandboxHandle handle);

    /**
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @return Pod 是否已经不在了（回收器对账用）
     */
    boolean podGone(K8sCluster cluster, SandboxHandle handle);

    /**
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @param lines   取尾部几行
     * @return 容器日志尾部，供 healthz 不通时把原因写进 stop_reason
     */
    String tailLogs(K8sCluster cluster, SandboxHandle handle, int lines);

    /**
     * 执行一条命令。
     *
     * @param cluster        目标集群
     * @param handle         Pod 定位
     * @param command        bash -lc 的脚本体
     * @param timeoutSeconds 容器侧超时
     * @return 结果
     */
    ExecResult exec(K8sCluster cluster, SandboxHandle handle, String command, long timeoutSeconds);

    /**
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @param path    工作目录内的相对路径
     * @return 文件内容
     */
    String readFile(K8sCluster cluster, SandboxHandle handle, String path);

    /**
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @param path    相对路径
     * @param content 内容
     */
    void writeFile(K8sCluster cluster, SandboxHandle handle, String path, String content);

    /**
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @param path    目录，"." 表示工作目录
     * @return 条目列表
     */
    List<SandboxFileEntry> listFiles(K8sCluster cluster, SandboxHandle handle, String path);

    /**
     * @param name 文件名
     * @param dir  是否目录
     * @param size 字节数（目录是 0）
     */
    record SandboxFileEntry(String name, boolean dir, long size) {
    }
}
