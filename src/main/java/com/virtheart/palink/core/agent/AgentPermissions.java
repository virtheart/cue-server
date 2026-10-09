package com.virtheart.palink.core.agent;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;

/**
 * 哪些工具需要用户点头。
 *
 * <p>这张表必须写全，不是"只关心要点头的那个"就够了：框架的默认决策是 ASK
 * （{@code PermissionEngine.checkPermission:139-202}），所以没列进来的工具一律挂起。
 * 沙盒那四个 ⑧ 之前不该挂起——它们没有卡片可点。
 *
 * <p>{@code ruleContent} 一律 null：{@code ToolBase.matchRule} 的默认实现是
 * {@code return ruleContent == null}（{@code ToolBase.java:205-207}），而 {@code @Tool} 方法
 * 编译出来的 {@code ReflectiveFunctionTool} 不覆写它。填了内容的规则看起来更精确，实际永不匹配。
 */
public final class AgentPermissions {

    /** 要用户点头的那个：改自己的设定。 */
    public static final String PERSONA_TOOL = "agent_update_persona";

    private AgentPermissions() {
    }

    /**
     * @return 每个任务都一样的权限上下文（无状态，可以每次新建）
     */
    public static PermissionContextState forTask() {
        return PermissionContextState.builder()
            // DEFAULT = "所有操作都需要显式放行规则"（PermissionMode.java:26）。
            // 不用 BYPASS（那会关掉整个引擎），也不用 DONT_ASK（它把 ASK 降级成 DENY，
            // 等于让"要点头"这件事静默变成"永远拒绝"）。
            .mode(PermissionMode.DEFAULT)
            .addAskRule(PERSONA_TOOL, rule(PERSONA_TOOL, PermissionBehavior.ASK))
            .addAllowRule("sandbox_exec", rule("sandbox_exec", PermissionBehavior.ALLOW))
            .addAllowRule("sandbox_write_file", rule("sandbox_write_file", PermissionBehavior.ALLOW))
            .addAllowRule("sandbox_read_file", rule("sandbox_read_file", PermissionBehavior.ALLOW))
            .addAllowRule("sandbox_list_files", rule("sandbox_list_files", PermissionBehavior.ALLOW))
            .build();
    }

    /**
     * @param name     工具名
     * @param behavior 行为
     * @return 一条按工具名整体匹配的规则（ruleContent 传 null 才有意义，source 标来源）
     */
    private static PermissionRule rule(String name, PermissionBehavior behavior) {
        return new PermissionRule(name, null, behavior, "palink");
    }
}
