package com.virtheart.palink.core.agent;

/** 任务状态常量。字符串入库（与 cue_agent.status 一致）。 */
public final class TaskStates {

    public static final String QUEUED = "QUEUED";

    public static final String RUNNING = "RUNNING";

    public static final String SUCCEEDED = "SUCCEEDED";

    public static final String FAILED = "FAILED";

    public static final String CANCELLED = "CANCELLED";

    private TaskStates() {
    }
}
