package com.virtheart.palink.core.sandbox;

/**
 * 沙箱活着、通道也通，但<b>这一条指令</b>被容器里的 agent 拒了（HTTP 4xx）。
 *
 * <p>它和 {@link SandboxUnavailableException} 必须是两个类型：容器侧的分档规则写在
 * {@code deploy/sandbox/README.md} 的错误表里——路径越界、文件不存在、命令太长、入参不是 JSON、
 * 沙箱正忙都是 4xx，缺二进制/磁盘故障/连不上才是 5xx 与 I/O 失败。混成一档的话，
 * 模型少打一个字符就等于"这个沙箱没了"，生命周期（Task 13）会去重建 Pod，而重建之后同一条指令还是 400。
 *
 * <p>工具面（Task 15）按 {@link #retryable()} 分两句话说：可重试的（正忙）劝模型稍后再发一次，
 * 不可重试的把 {@link #detail()} 原样喂回去让它改指令。
 *
 * <p>{@link #status()} 一般是 agent 回的那个 4xx；只有一种情况不是：入参大到还没出网关就被拦下时
 * 是网关自己给的 413——那一趟请求根本没发到容器。
 *
 * <p>与 {@link SandboxUnavailableException} 的共同父类是 {@link SandboxFailureException}：
 * catch 那一个类型就能接住"任何一种沙箱失败"；这一档的 {@link #reason()} 恒为
 * {@link Reason#INSTRUCTION_REJECTED}，包括入参大到还没出网关就被拦下那种（同一处置：喂回模型，不重建 Pod）。
 */
public class SandboxInstructionException extends SandboxFailureException {

    /** agent 的 {@code detail}（拿不到时是响应体摘要）。 */
    private final String detail;

    /** 换一个时刻再发一次有可能成：目前只有"沙箱正忙"这一种。 */
    private final boolean retryable;

    /**
     * @param status    agent 回的 4xx 状态码
     * @param agentPath 哪条 agent 路径拒的
     * @param detail    agent 给的原因（已保证非空）
     * @param retryable 是否值得重试
     */
    public SandboxInstructionException(int status, String agentPath, String detail, boolean retryable) {
        super(Reason.INSTRUCTION_REJECTED, agentPath, status,
            "沙箱拒绝了这条指令（HTTP " + status + "，" + agentPath + "）：" + detail
                + (retryable ? "〔可重试：换一个时刻再发〕" : ""),
            null);
        this.detail = detail;
        this.retryable = retryable;
    }

    /**
     * @return agent 回的状态码（网关就地拒下的 413 是网关给的，不是 agent 给的）
     */
    public int status() {
        return httpStatus();
    }

    /**
     * @return 给模型看的原因（容器侧的 {@code detail}，不是栈）
     */
    public String detail() {
        return detail;
    }

    /**
     * @return true 表示"沙箱正忙"这类换个时刻就能过的拒绝
     */
    public boolean retryable() {
        return retryable;
    }
}
