package com.virtheart.palink.core.agent;

import com.virtheart.palink.core.model.PersonaPrompt;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 权限规则表：只有 agent_update_persona 要点头，四个 sandbox_* 明确放行。
 *
 * <p>为什么单独钉一张表而不是测引擎行为：框架的默认决策是 ASK
 * （{@code PermissionEngine:139-202}），所以这张表上**少一条 ALLOW 就是一个静默的产品事故**——
 * 沙盒工具会挂起、等一张永远不会出现的卡片。测表比测引擎便宜，也比它稳定。
 */
class AgentPermissionsTest {

    @Test
    void 五个工具各有各的行为() {
        PermissionContextState context = AgentPermissions.forTask();
        Map<String, List<PermissionRule>> ask = context.getAskRules();
        Map<String, List<PermissionRule>> allow = context.getAllowRules();

        assertThat(ask).containsKey("agent_update_persona");
        assertThat(allow).containsKeys("sandbox_exec", "sandbox_write_file", "sandbox_read_file",
            "sandbox_list_files");
        assertThat(ask).doesNotContainKeys("sandbox_exec", "sandbox_write_file",
            "sandbox_read_file", "sandbox_list_files");
    }

    @Test
    void 规则的rule_content一律为null_因为Tool方法只认工具名级规则() {
        PermissionContextState context = AgentPermissions.forTask();
        var all = java.util.stream.Stream.concat(
            context.getAskRules().values().stream(),
            context.getAllowRules().values().stream()).flatMap(List::stream).toList();

        assertThat(all).isNotEmpty();
        // ToolBase.matchRule 的默认实现是 `return ruleContent == null`：填了内容的规则对 @Tool 永不匹配，
        // 一条"看起来更精确"的规则等于一条没有规则。
        assertThat(all).allMatch(rule -> rule.ruleContent() == null);
    }

    @Test
    void 行为枚举与规则自洽() {
        PermissionContextState context = AgentPermissions.forTask();

        // 两个 getter 返回的都是 Map<String, List<PermissionRule>>：一个工具名可以挂多条规则，
        // 我们每个名字只挂一条，所以取 singleElement（AssertJ 3.27.7 没有 single()）——
        // 它同时钉"只挂了一条"和"那一条的行为"，比 get(名字) 直接比对象多一半信息。
        assertThat(context.getAskRules().get("agent_update_persona")).singleElement()
            .satisfies(rule -> assertThat(rule.behavior()).isEqualTo(PermissionBehavior.ASK));
        assertThat(context.getAllowRules().get("sandbox_exec")).singleElement()
            .satisfies(rule -> assertThat(rule.behavior()).isEqualTo(PermissionBehavior.ALLOW));
    }

    /**
     * 提示词里那句契约与规则表上的 ASK 键必须是同一个名字（Task 2 复核留下的跨任务约束）。
     *
     * <p>{@code PersonaPrompt.CONTRACT} 硬写着"要改它们只能调用 agent_update_persona 提议"，
     * {@code AgentPermissions.PERSONA_TOOL} 是这张表上的键——两处各写一遍，今天没有任何东西对查。
     * 一边改名等于"提示词让模型去调一个没被门控的工具"：模型照常调，引擎走默认 ASK 之外的那条路，
     * 而授权卡永远不会出现。这个错只有两处文本对上才能防住。
     */
    @Test
    void 提示词契约里的工具名就是规则表上的那个键() {
        assertThat(PersonaPrompt.CONTRACT).contains(AgentPermissions.PERSONA_TOOL);
    }
}
