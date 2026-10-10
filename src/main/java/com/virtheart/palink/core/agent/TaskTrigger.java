package com.virtheart.palink.core.agent;

/**
 * cue_task 的触发源。
 *
 * <p>{@link #CONFIRM} 不带来新的用户消息：它只是把上一轮被挂起的那次调用跑完。
 * 单列一个值而不是复用 USER，是为了让"这一轮没有用户输入"在账上看得出来——
 * 恢复轮的历史里，最后一条是卡片消息而不是人话。
 */
public final class TaskTrigger {

    /** 用户消息。 */
    public static final String USER = "USER";

    /** 定时。 */
    public static final String TIMER = "TIMER";

    /** Webhook。 */
    public static final String WEBHOOK = "WEBHOOK";

    /** 用户点了授权卡。 */
    public static final String CONFIRM = "CONFIRM";

    private TaskTrigger() {
    }
}
