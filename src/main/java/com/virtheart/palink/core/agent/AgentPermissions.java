package com.virtheart.palink.core.agent;

import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;

/**
 * 哪些工具需要用户点头。
 *
 * <p>这张表必须写全，不是"只关心要点头的那个"就够了：框架的默认决策是 ASK
 * （{@code PermissionEngine.checkPermission:139-202}）。但"没列进来的工具一律挂起"这句话
 * 不是无条件的，它靠三个前提，改任何一个都要重写它：
 * ①这里每个工具都是 {@code @Tool} 方法编译出来的 {@code ReflectiveFunctionTool}，
 * 它不覆写 {@code ToolBase.checkPermissions}——默认返回 PASSTHROUGH
 * （{@code ToolBase.java:196-199}），于是引擎第 3 步（工具自查，排在 allow 规则**之前**，
 * {@code PermissionEngine:156-177}）什么也不决定；一个会自查 ASK/DENY 的工具能绕过这张表。
 * ②模式是 DEFAULT：EXPLORE/ACCEPT_EDITS 会把只读工具直接放行（{@code PermissionEngine:212-262}），
 * BYPASS 干脆跳过整套规则评估（{@code PermissionEngine:189-196}）。
 * ③上下文非平凡——{@code isTrivial()} 为真时框架走轻量路径，整张表根本不被读取
 * （{@code ReActAgent.java:3156}）。
 *
 * <p>沙盒那四个在授权卡（Task 12）出现之前不该挂起——它们没有卡片可点。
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
     * @return 每个任务都一样的权限上下文（无状态，可以每次新建；build 完的表是冻结的副本，
     *         两个实例按值相等——{@code PermissionContextState.equals} 比五样：mode、
     *         workingDirectories 与 allow/deny/ask 三张表（{@code PermissionContextState.java:169-173}））
     */
    public static PermissionContextState forTask() {
        return PermissionContextState.builder()
            // DEFAULT = "所有操作都需要显式放行规则"（PermissionMode.java:26）。
            // 换任何一个模式，这张表都会换个门被关掉，而回合照样跑绿：
            // BYPASS 跳过整套规则评估（PermissionEngine:189-196），DONT_ASK 把"要点头"静默
            // 降级成"永远拒绝"（:318-333），EXPLORE/ACCEPT_EDITS 让只读工具在规则之前放行（:212-262）。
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
