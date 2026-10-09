package com.virtheart.palink.core.agent;

import com.virtheart.palink.core.model.PersonaPrompt;
import com.virtheart.palink.entity.Agent;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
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
 *
 * <p>但"表写对了"只是门开着的必要条件，还有两扇能让它静默关上，所以这里一并钉住：
 * 模式必须是 DEFAULT（引擎只在 allow 规则**之后**才看模式，改 BYPASS/DONT_ASK 今天一路绿），
 * 上下文必须非平凡（{@code isTrivial()} 就是框架自己的 useEngine 开关）。
 */
class AgentPermissionsTest {

    @Test
    void 五个工具各有各的行为() {
        PermissionContextState context = AgentPermissions.forTask();
        Map<String, List<PermissionRule>> ask = context.getAskRules();
        Map<String, List<PermissionRule>> allow = context.getAllowRules();

        assertThat(ask).containsKey("agent_update_persona");
        // 表的边界也钉住：要点头的只有那一个（多挂一条 ASK = 多一个没人点的卡片），
        // 而 DENY 一张都不该有——这里没有"永远不许模型碰"的工具，白名单是 AgentToolPolicy 管的。
        assertThat(ask.keySet()).containsExactly(AgentPermissions.PERSONA_TOOL);
        assertThat(context.getDenyRules()).isEmpty();
        assertThat(allow).containsKeys("sandbox_exec", "sandbox_write_file", "sandbox_read_file",
            "sandbox_list_files");
        assertThat(ask).doesNotContainKeys("sandbox_exec", "sandbox_write_file",
            "sandbox_read_file", "sandbox_list_files");
    }

    /**
     * 模式与"平凡"这两个开关。
     *
     * <p>{@code PermissionEngine.checkPermission} 只在 143-201 的**最后两步**看模式：BYPASS 在
     * :189-196、DONT_ASK 的降级在 :318-333，都排在 allow 规则之后。今天四个沙盒工具各有显式
     * ALLOW、而 ASK 那条的目标（{@code agent_update_persona}）要 Task 5 才注册，于是
     * {@code .mode(BYPASS)} / {@code DONT_ASK} / {@code ACCEPT_EDITS} 三种改法下整套测试
     * 原样全绿（复核实测：一条都不红），而这道门已经关了。
     */
    @Test
    void 模式是DEFAULT且上下文非平凡() {
        PermissionContextState context = AgentPermissions.forTask();

        assertThat(context.getMode()).isEqualTo(PermissionMode.DEFAULT);
        // ReActAgent.java:3156 `boolean useEngine = !state.getPermissionContext().isTrivial()`：
        // 平凡的上下文走轻量路径（只看工具自己的 checkPermissions），这张表就从另一扇门被整体绕过。
        assertThat(context.isTrivial()).isFalse();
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
     * <p>别把它读成"名字漂了就没被门控"：默认决策本来就是 ASK（{@code PermissionEngine:198-201}），
     * 一个没列进表里的工具照样挂起。真正的代价有两条：①这条 ASK **规则**变成一条死规则，
     * Task 6 按工具名去账本里找那条挂起记录会找不到——挂起但无卡；②契约那句是模型唯一读到的
     * 调用指引，它漂到别的名字上，模型就会去调一个 toolkit 里压根没注册过的工具。
     *
     * <p>断言走公开的生产者 {@code PersonaPrompt.compose} 而不是它内部那个常量：
     * 两个方向的漂移都要红，顺带还钉住"这句契约真进了模型看到的文本"。
     */
    @Test
    void 提示词契约里的工具名就是规则表上的那个键() {
        Agent agent = new Agent();
        agent.setGender("FEMALE");

        assertThat(PersonaPrompt.compose(agent)).contains(AgentPermissions.PERSONA_TOOL);
    }
}
