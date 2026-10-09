package com.virtheart.palink.core.agent;

/**
 * 未决授权的状态。
 *
 * <p>四个值各管一件事：ALLOWED 与 DENIED 是表了态的两种，EXPIRED 是"没表态"的收场。
 * 挤成"一个布尔 + 一个已处理标记"就分不清"用户拒了"和"用户根本没看"。
 */
public final class ConfirmStates {

    /** 待确认。 */
    public static final String PENDING = "PENDING";

    /** 用户点了同意，工具已放行执行。 */
    public static final String ALLOWED = "ALLOWED";

    /** 用户点了拒绝。 */
    public static final String DENIED = "DENIED";

    /** 过期或被新消息顶掉：没人表过态。 */
    public static final String EXPIRED = "EXPIRED";

    private ConfirmStates() {
    }
}
