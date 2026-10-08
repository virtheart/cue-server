package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.Agent;

/**
 * 工具可见性判定。
 *
 * <p>口径：白名单为空表示不限制；黑名单永远压过白名单（spec §5）；比对忽略大小写与空格，
 * 因为这几列是人手写进库的。
 */
public final class AgentToolPolicy {

    private AgentToolPolicy() {
    }

    /**
     * @param agent    智能体行
     * @param toolName 工具名
     * @return 这个 Agent 能不能看见并使用该工具
     */
    public static boolean allowed(Agent agent, String toolName) {
        if (contains(agent.getToolsDeny(), toolName)) {
            return false;
        }
        String allow = agent.getToolsAllow();
        if (allow == null || allow.isBlank()) {
            return true;
        }
        return contains(allow, toolName);
    }

    private static boolean contains(String csv, String toolName) {
        if (csv == null || csv.isBlank()) {
            return false;
        }
        for (String item : csv.split(",")) {
            if (item.trim().equalsIgnoreCase(toolName)) {
                return true;
            }
        }
        return false;
    }
}
