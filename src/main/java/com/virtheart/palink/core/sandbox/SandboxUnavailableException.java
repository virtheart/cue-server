package com.virtheart.palink.core.sandbox;

/**
 * 沙盒起不来或执行通道不可用。
 *
 * <p>工具面（Task 15）把它转成结构化失败 {@code {ok:false, reason:"SANDBOX_UNAVAILABLE"}}，
 * 让模型看得见并收敛，而不是收到一个异常栈（spec §5）。<b>执行途中</b>收到这一档时
 * 生命周期（Task 13）只<b>上报、不重建</b>：重建 Pod 发生在对账（Task 14）证明那个 Pod 真的不在之后，
 * 而不是某一次 5xx 的当场——见 {@code SandboxLifecycle} 类注释的"执行面不改档"那一段。
 * 唯一在本层就动用"重建"语义的是建立路径（{@code acquire} 里建失败的那两档收尾）。
 *
 * <p><b>它只代表"这个沙箱的问题"这一档</b>：容器侧的 agent 把"这条指令本身不行"（路径越界、文件不存在、
 * 命令太长、沙箱正忙）一律回 4xx，把"这个沙箱有问题"（缺二进制、磁盘/内核故障、连不上、响应不是 JSON）
 * 回 5xx 或干脆不回（{@code deploy/sandbox/README.md} 的错误分档表）。把 4xx 也读成"沙箱没了"，
 * 模型少打一个字符就变成重建 Pod——那一档在 {@link SandboxInstructionException}。
 *
 * <p>与 {@link SandboxInstructionException} 的共同父类是 {@link SandboxFailureException}：
 * "任何一种沙箱失败"只需 catch 那一个类型。这一档具体是哪类问题看 {@link #reason()} 与
 * {@link #httpStatus()}，不要匹配消息字串。
 */
public class SandboxUnavailableException extends SandboxFailureException {

    /**
     * 全量构造：网关内部所有沙箱级失败都走这一条（拼装口径统一在
     * {@link Fabric8SandboxGateway} 的 {@code sandboxFailure} 里，那里负责带上集群与 Pod 的身份并记一次日志）。
     *
     * @param reason     失败原因
     * @param agentPath  哪条 agent 路径，Pod 生命周期那几条传 null
     * @param httpStatus 已知状态码，没有传 {@link #NO_HTTP_STATUS}
     * @param message    给人看的说明
     * @param cause      底层原因，可为 null
     */
    public SandboxUnavailableException(Reason reason, String agentPath, int httpStatus, String message, Throwable cause) {
        super(reason, agentPath, httpStatus, message, cause);
    }

    /**
     * 没有 HTTP 语义、也不涉及具体 agent 路径的那一档（Pod 生命周期、集群客户端）。
     *
     * @param reason  失败原因
     * @param message 给人看的说明
     */
    public SandboxUnavailableException(Reason reason, String message) {
        this(reason, null, NO_HTTP_STATUS, message, null);
    }

    /**
     * @param reason  失败原因
     * @param message 给人看的说明
     * @param cause   底层原因
     */
    public SandboxUnavailableException(Reason reason, String message, Throwable cause) {
        this(reason, null, NO_HTTP_STATUS, message, cause);
    }

    /**
     * @param reason     失败原因
     * @param agentPath  哪条 agent 路径
     * @param httpStatus 已知状态码
     * @param message    给人看的说明
     */
    public SandboxUnavailableException(Reason reason, String agentPath, int httpStatus, String message) {
        this(reason, agentPath, httpStatus, message, null);
    }

    /**
     * 生命周期（Task 13）自己拒掉的那一档：架构准入不过、池里没有合格候选、1:1 占位被抢走、
     * 这一行已被并发改走、沙盒已终态。这些都在容器那条 HTTP 通道之外，所以固定
     * {@link Reason#LIFECYCLE_REFUSAL}、没有 agent 路径也没有状态码。
     *
     * @param message 给人看的说明（要落进 {@code stop_reason}，得说清是哪个镜像/哪一行）
     */
    public SandboxUnavailableException(String message) {
        this(Reason.LIFECYCLE_REFUSAL, null, NO_HTTP_STATUS, message, null);
    }

    /**
     * 同上一条，并把底层原因留在 cause 上——结构化字段不许被消息字串替换掉：
     * 例如 {@code ClusterExhaustedException.shortfalls()} 还在，Task 15 要分档就 instanceof 去取。
     *
     * @param message 给人看的说明
     * @param cause   底层原因
     */
    public SandboxUnavailableException(String message, Throwable cause) {
        this(Reason.LIFECYCLE_REFUSAL, null, NO_HTTP_STATUS, message, cause);
    }
}
