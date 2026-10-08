package com.virtheart.palink.core.sandbox;

/**
 * 沙盒起不来或执行通道不可用。
 *
 * <p>工具面（Task 15）把它转成结构化失败 {@code {ok:false, reason:"SANDBOX_UNAVAILABLE"}}，
 * 让模型看得见并收敛，而不是收到一个异常栈（spec §5）。
 *
 * <p><b>它只代表"这个沙箱的问题"这一档</b>：容器侧的 agent 把"这条指令本身不行"（路径越界、文件不存在、
 * 命令太长、沙箱正忙）一律回 4xx，把"这个沙箱有问题"（缺二进制、磁盘/内核故障、连不上、响应不是 JSON）
 * 回 5xx 或干脆不回（{@code deploy/sandbox/README.md} 的错误分档表）。把 4xx 也读成"沙箱没了"，
 * 模型少打一个字符就变成重建 Pod——那一档在 {@link SandboxInstructionException}。
 */
public class SandboxUnavailableException extends RuntimeException {

    /**
     * @param message 给人看的说明
     * @param cause   底层原因
     */
    public SandboxUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * @param message 给人看的说明
     */
    public SandboxUnavailableException(String message) {
        super(message);
    }
}
