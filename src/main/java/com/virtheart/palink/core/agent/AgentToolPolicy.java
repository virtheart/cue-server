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
        if (denied(agent, toolName)) {
            return false;
        }
        String allow = agent.getToolsAllow();
        if (allow == null || allow.isBlank()) {
            return true;
        }
        return contains(allow, toolName);
    }

    /**
     * 黑名单那半个判断，单独问。
     *
     * <p>为什么要有它：自我设定工具不吃白名单（spec §0 决定 5——改自己设定是 Agent 的自带能力），
     * 但"黑名单永远压过白名单"这条既有口径对它同样成立。工厂注册它之后只能按这一个摘：
     * 拿 {@code allowed} 去问，等于让一个"不该支配它"的白名单开始支配它。
     *
     * @param agent    智能体行
     * @param toolName 工具名
     * @return {@code tools_deny} 里列没列它（不看白名单；口径与 {@code allowed} 一致，忽略大小写与空格）
     */
    public static boolean denied(Agent agent, String toolName) {
        return contains(agent.getToolsDeny(), toolName);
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
