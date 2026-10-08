package com.virtheart.palink.core.sandbox;

/**
 * 两档沙箱失败的共同父类。
 *
 * <p>存在的理由只有一条：调用方绝大多数时候不关心失败落在哪一档，它只想知道"这个沙箱出问题了"——
 * 生命周期（Task 13）在 {@code finally} 里、回收器（Task 14）在扫描循环里都只写一次
 * {@code catch (SandboxFailureException)}，而不是并排两个 catch 漏掉第三个。
 * 真要分档时再往下分：{@link SandboxInstructionException}（这条指令的问题）与
 * {@link SandboxUnavailableException}（这个沙箱的问题）。
 *
 * <p>{@link Reason} 是<b>结构化</b>的失败原因，配 {@link #httpStatus()} 用。它的存在是为了让
 * "RBAC 没配" / "Pod 被驱逐" / "连接被重置" 这三种运维上要分开处置的情况，在调用方那边
 * 不必靠 {@code message.contains("forbidden")} 这种字串匹配来分辨——字串会随措辞变，编码不会：
 * <ul>
 *   <li>RBAC 没给 {@code pods/proxy} → {@link Reason#API_SERVER_STATUS} + {@code httpStatus()==403}</li>
 *   <li>Pod 被节点驱逐/已删 → {@link Reason#API_SERVER_STATUS} + {@code httpStatus()==404}</li>
 *   <li>连接被重置、读超时 → {@link Reason#TRANSPORT_FAILURE} + {@code httpStatus()==-1}</li>
 * </ul>
 */
public abstract class SandboxFailureException extends RuntimeException {

    /**
     * 失败原因。分档只由"是哪一类东西坏了"决定，不由措辞决定。
     */
    public enum Reason {

        /** 该集群的 fabric8 客户端建不起来（缺 update_time / 地址漂移 / 解不开密文）。 */
        CLIENT_UNAVAILABLE,

        /** Pod 在给定秒数内没 Ready（镜像拉不下来、节点没资源、探针不过）。 */
        POD_NOT_READY,

        /** Pod Ready 了但 {@code /healthz} 不达标：agent 没起来或档位承诺的运行时看不见。 */
        HEALTHZ_NOT_READY,

        /** Pod 侧的 K8s API 调用（create/delete/get/log）自己抛了，多半是 RBAC 或连接层面。 */
        POD_API_FAILURE,

        /** 连不上、读超时、连接被重置——这一档根本没有 HTTP 语义可言。 */
        TRANSPORT_FAILURE,

        /** 执行面回了非 2xx 且响应体不是 K8s 的 Status（agent 自己的 5xx 在这里）。 */
        HTTP_ERROR,

        /** 响应体是 {@code {"kind":"Status",…}}：那是 API Server 替 Pod 答的话（403/404/驱逐）。 */
        API_SERVER_STATUS,

        /** 2xx 但响应体不是 agent 的形状（HTML、数组、entries 里混了非对象）——版本失配或中间有人代答。 */
        BAD_ENVELOPE,

        /** 响应体大过网关上限：镜像里的截断口径与这份代码不是同一版本。 */
        RESPONSE_TOO_LARGE,

        /** agent 明确拒了这条指令（4xx 且形状来自容器里的 agent）。 */
        INSTRUCTION_REJECTED,

        /**
         * 生命周期（Task 13）自己拒掉的，压根没走到容器那条 HTTP 通道：镜像架构准入不过、
         * 集群池里没有合格候选、1:1 占位被并发的另一方抢走、这一行已被回收器改走、沙盒已终态。
         *
         * <p>单独一档而不是借用上面任何一个：那十个说的都是"传输链路的哪一段坏了"，
         * 而这一档的处置是"改配置/等一等再来"，不是"修集群"。
         */
        LIFECYCLE_REFUSAL
    }

    /** 没有 HTTP 语义时 {@link #httpStatus()} 的值。 */
    public static final int NO_HTTP_STATUS = -1;

    private final Reason reason;

    /** agent 侧路径（{@code /exec}、{@code /files/read}…）；Pod 生命周期那几条是 null。 */
    private final String agentPath;

    private final int httpStatus;

    /**
     * @param reason     失败原因，不许为 null（新增一档就加一个枚举值）
     * @param agentPath  哪条 agent 路径，可为 null
     * @param httpStatus 已知 HTTP 状态码，没有就传 {@link #NO_HTTP_STATUS}
     * @param message    给人看的说明（必须自带集群与 Pod 的身份，见 {@link Fabric8SandboxGateway}）
     * @param cause      底层原因，可为 null
     */
    protected SandboxFailureException(Reason reason, String agentPath, int httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.reason = java.util.Objects.requireNonNull(reason, "沙箱失败必须带一个 Reason");
        this.agentPath = agentPath;
        this.httpStatus = httpStatus;
    }

    /**
     * @return 结构化的失败原因
     */
    public Reason reason() {
        return reason;
    }

    /**
     * @return 哪条 agent 路径出的事；Pod 生命周期那几条返回 null
     */
    public String agentPath() {
        return agentPath;
    }

    /**
     * @return 已知 HTTP 状态码；连不上、Pod 生命周期这类没有状态码的返回 {@link #NO_HTTP_STATUS}
     */
    public int httpStatus() {
        return httpStatus;
    }

    /**
     * @return true 表示这一档没有 HTTP 语义（{@link #httpStatus()} 是 {@link #NO_HTTP_STATUS}）
     */
    public boolean hasHttpStatus() {
        return httpStatus != NO_HTTP_STATUS;
    }
}
