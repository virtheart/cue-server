package com.virtheart.palink.core.agent;

import java.util.Set;

/** 任务状态常量。字符串入库（与 cue_agent.status 一致），终态三条一起判。 */
public final class TaskStates {

    public static final String QUEUED = "QUEUED";

    public static final String RUNNING = "RUNNING";

    public static final String SUCCEEDED = "SUCCEEDED";

    public static final String FAILED = "FAILED";

    public static final String CANCELLED = "CANCELLED";

    private static final Set<String> TERMINAL = Set.of(SUCCEEDED, FAILED, CANCELLED);

    private TaskStates() {
    }

    /**
     * @param status 待判的状态
     * @return 是否终态（终态行不再占这个 Agent 的执行位）
     */
    public static boolean isTerminal(String status) {
        return TERMINAL.contains(status);
    }
}
