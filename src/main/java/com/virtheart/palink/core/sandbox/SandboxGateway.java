package com.virtheart.palink.core.sandbox;

import com.virtheart.palink.entity.K8sCluster;

import java.util.List;

/**
 * 沙盒执行面的口子：建/等/删 Pod，加四次 HTTP 调用。
 *
 * <p>存在的理由是让生命周期（Task 13）与工具面（Task 15）能对着假实现测状态机与返回结构，
 * 不必每次起真容器。真实现只有 {@link Fabric8SandboxGateway} 一个。
 *
 * <p><b>失败只有两档，且只有两个类型</b>：这个口子向外抛的一律是 {@link SandboxFailureException} 的
 * 子类——{@link SandboxInstructionException}（这条指令的问题，喂回模型）或
 * {@link SandboxUnavailableException}（这个沙箱的问题，交生命周期）。成功路径上的响应体解析也在档位之内：
 * 200 但 body 不是 agent 的形状、是 K8s 的 {@code Status}、条目不是对象，都归沙箱级，
 * 不会以 {@code JSONException}/{@code ClassCastException} 逃出这一层。
 *
 * <p>与 brief（Task 12 Step 2）的<b>三处偏离</b>，都是复核之后刻意改的，不是笔误：
 * <ol>
 *   <li>{@link #readFile} 从 {@code String} 变成 {@link FileContent}，{@link #listFiles} 从
 *       {@code List<SandboxFileEntry>} 变成 {@link FileListing}。容器侧在这两条路径上都会回
 *       {@code truncated}（读 64 KiB 截断、目录超过 2000 条），而 {@code README.md} 把
 *       {@code truncated} 定为"这段输出是不是全文"的唯一权威。返回裸 String/List 等于把这一位丢掉，
 *       Task 15 就再也分不清"文件就这样"和"文件被截了"。趁 Task 13/15 还没写、没有调用方时改，
 *       代价只是这几个文件。</li>
 *   <li>{@link #waitReady} 的 {@code timeoutSeconds} 现在是<b>墙上时间</b>口径：ready 之后那段
 *       {@code /healthz} 收敛窗口按截止时刻（deadline）轮询，不再是"轮数 × 每轮的 HTTP 等待"。
 *       这一层对外承诺的就是"最长等这么多秒"，Task 13 的 STARTING 预算可以直接照它算。</li>
 *   <li>{@link #exec} 的 {@code timeoutSeconds} 由网关夹到 {@code [1, 600]}（容器侧的
 *       {@code MAX_TIMEOUT}）：传 0 或负数不再是"让 agent 自己决定"——agent 把 {@code <=0} 读成 60，
 *       而 HTTP 侧只等 10 秒，正是这一层最不该出现的倒挂。写进入参的 {@code timeout_seconds} 与
 *       本侧等待都由夹好后的同一个值推出来。</li>
 * </ol>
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
     * 等 Pod ready 且容器里的 /healthz 通（python 与 node 两个运行时都看得见才算通）。
     *
     * @param cluster        目标集群
     * @param handle         Pod 定位
     * @param timeoutSeconds 等待上限，<b>墙上时间</b>口径：Pod ready 那一段按它限时，
     *                       ready 之后的 {@code /healthz} 收敛窗口另有上限
     *                       （见 {@link Fabric8SandboxGateway#HEALTHZ_WINDOW_SECONDS}），
     *                       两段都是 deadline 循环，不会按轮数放大
     * @throws SandboxUnavailableException 超时、Pod 起不来或 healthz 一直不达标
     *                                      （{@code reason()} 分别是
     *                                      {@link SandboxFailureException.Reason#POD_NOT_READY}、
     *                                      {@link SandboxFailureException.Reason#POD_API_FAILURE}、
     *                                      {@link SandboxFailureException.Reason#HEALTHZ_NOT_READY}）
     */
    void waitReady(K8sCluster cluster, SandboxHandle handle, long timeoutSeconds);

    /**
     * 删 Pod。不存在不算错（幂等）。
     *
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @throws SandboxUnavailableException K8s API 那一侧真出问题时（RBAC、连接层），不会让
     *                                      {@code KubernetesClientException} 裸逃到调用方的 finally 里
     */
    void deletePod(K8sCluster cluster, SandboxHandle handle);

    /**
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @return Pod 是否已经不在了（回收器对账用）。判据是三条而不是"同名对象还在不在"（Ruling 46）：
     *         查不到、{@code podUid} 非空而与查到的 uid 不等、查到的 phase 是 {@code Failed}/{@code Succeeded}
     *         ——被驱逐或 {@code OOMKilled} 的 Pod 对象<strong>仍然存在</strong>，只看存在性会漏掉它。
     *         详见 {@link Fabric8SandboxGateway#podGone(K8sCluster, SandboxHandle)}
     * @throws SandboxUnavailableException 问不成（RBAC、连接层）——返回 false 与抛异常是两回事：
     *                                     "确认还在"和"没确认成"不能混给回收器
     */
    boolean podGone(K8sCluster cluster, SandboxHandle handle);

    /**
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @param lines   取尾部几行
     * @return 容器日志尾部，供 healthz 不通时把原因写进 stop_reason；取不到是一段说明文字而不是异常
     *         （这条在失败消息的拼装路径上，不能再炸一次）
     */
    String tailLogs(K8sCluster cluster, SandboxHandle handle, int lines);

    /**
     * 执行一条命令。
     *
     * <p>不幂等，所以这一条走的是<b>零重试</b>的执行通道：模型写的命令重跑一次的后果不由传输层决定
     * （见 {@link Fabric8SandboxGateway} 的"执行通道一次就是只有一次"一节）。
     *
     * @param cluster        目标集群
     * @param handle         Pod 定位
     * @param command        bash -lc 的脚本体
     * @param timeoutSeconds 容器侧超时；网关夹到 {@code [1, 600]}，本侧 HTTP 等待 = 夹好后的值 + 余量
     * @return 结果（{@code truncated} 是"stdout/stderr 是不是被切过"的唯一权威）
     */
    ExecResult exec(K8sCluster cluster, SandboxHandle handle, String command, long timeoutSeconds);

    /**
     * 读工作目录内的一个文件。
     *
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @param path    工作目录内的相对路径
     * @return 内容与是否被截断：容器侧按 64 KiB 截，{@code truncated==true} 时
     *         {@code content} 就是前一段，调用方（Task 15）不许把它当全文报给模型
     * @throws SandboxInstructionException 文件不存在、路径越界（4xx 那一档）
     */
    FileContent readFile(K8sCluster cluster, SandboxHandle handle, String path);

    /**
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @param path    相对路径
     * @param content 内容
     */
    void writeFile(K8sCluster cluster, SandboxHandle handle, String path, String content);

    /**
     * 列目录。
     *
     * @param cluster 目标集群
     * @param handle  Pod 定位
     * @param path    目录，"." 表示工作目录
     * @return 条目与列表是否被截断：容器侧超过 2000 条就只给前 2000 条并把这一位置成 true，
     *         少了它调用方会把"看上去就这些"当成"目录里就这些"
     */
    FileListing listFiles(K8sCluster cluster, SandboxHandle handle, String path);

    /**
     * @param name 文件名
     * @param dir  是否目录
     * @param size 字节数（目录是 0）
     */
    record SandboxFileEntry(String name, boolean dir, long size) {
    }

    /**
     * 一次读文件的结果。
     *
     * @param content   文件内容（UTF-8 解不开的位置容器侧已经换成 U+FFFD）
     * @param truncated 容器侧是否截过（64 KiB 上限）；true 时 content 只是开头那一段
     */
    record FileContent(String content, boolean truncated) {
    }

    /**
     * 一次列目录的结果。
     *
     * @param entries   条目（已按名字排序，容器侧做的）
     * @param truncated 条目数是否撞上了容器侧的 2000 条上限；true 时后面还有名字没给出来
     */
    record FileListing(List<SandboxFileEntry> entries, boolean truncated) {
    }
}
