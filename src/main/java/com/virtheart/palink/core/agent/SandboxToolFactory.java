package com.virtheart.palink.core.agent;

import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 按 Agent 建 Toolkit。
 *
 * <p>每个任务一个新 Toolkit + 新 SandboxTools：上下文（agentId/userId/taskId）在构造里绑定，
 * 于是"两个并发任务串到同一个沙盒"这种事在对象图上就不可能成立。
 */
@Component
@RequiredArgsConstructor
public class SandboxToolFactory {

    /**
     * 四个工具名，白名单按它们过滤。
     *
     * <p>包级私有不是为了让测试能碰它：{@code AgentPermissions} 与它的测试都在同一个包里，
     * 那里有一条断言把这一列与权限表的 ALLOW 键钉成同一张名单——同一份名单写在两处，
     * 只改一边就是一道门静默换档，而两边都在的包内可见性足够把它查出来（不必放开成 public）。
     */
    static final List<String> TOOL_NAMES = List.of(
        "sandbox_exec", "sandbox_write_file", "sandbox_read_file", "sandbox_list_files");

    private final SandboxLifecycle lifecycle;

    /** 改自我设定那一条要写 cue_agent；身份仍走下面 forTask 的 context，不走参数。 */
    private final AgentMapper agentMapper;

    /**
     * @param agent   智能体行（提供 tools_allow / tools_deny，也是自我设定的比对基线）
     * @param context 本次调用的归属上下文
     * @return 只含该 Agent 可见工具的 Toolkit
     */
    public Toolkit forTask(Agent agent, SandboxCallContext context) {
        // 可见列先算出来交给 SandboxTools：它的 TOOL_NOT_REGISTERED 兜底判定必须与模型看见的一致，
        // 否则"绕过工厂直接调"会打到一个已经摘掉的工具上
        List<String> visible = TOOL_NAMES.stream()
            .filter(name -> AgentToolPolicy.allowed(agent, name))
            .toList();
        // 串行执行（Ruling 64）：ToolkitConfig.parallel 默认 true，一整批 concurrencySafe 的读工具
        // 会被 Flux.mergeSequential 并排跑——沙盒本来就是串行执行环境，并发只会带来两类坏账：
        // 重复 acquire，以及两条 exec 撞容器的 busy 锁（4xx）。并行在这里没有任何收益。
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.registerTool(new SandboxTools(lifecycle, context, visible));
        // 自我设定工具：身份同样在构造里绑定，模型伪造不了 agentId/userId。
        // 它不进 TOOL_NAMES——那四个是"沙盒能力"的白名单口径，而改自己设定是 Agent 的自带能力，
        // 不该被 tools_allow 支配（spec §0 决定 5）。
        toolkit.registerTool(new PersonaTools(agentMapper, agent, context));
        // 但"黑名单永远压过白名单"这条对它照样成立（AgentToolPolicy 的既有口径）：管理员往 tools_deny
        // 写 agent_update_persona 就必须真的没有这个工具，所以只过 deny 那半个判断来摘。
        // 摘掉之后 AgentPermissions.forTask() 里那条 ASK 规则就指向一个不存在的工具，这没有副作用：
        // Task 3 之后普通回合每轮先清会话状态键、每轮的 permissionContext 都是 builder 现给的那份权威，
        // 这张表不是跨轮的状态，要关一个工具只摘 Toolkit 里的这一个就够。
        if (AgentToolPolicy.denied(agent, AgentPermissions.PERSONA_TOOL)) {
            toolkit.removeTool(AgentPermissions.PERSONA_TOOL);
        }
        // registerTool 会把对象上所有 @Tool 方法都登记，白名单只能登记完再摘：
        // 挡不住 schema 的"过滤"等于没过滤——模型会去调一个本不该有的工具，然后拿到 TOOL_NOT_REGISTERED
        for (String name : TOOL_NAMES) {
            if (!visible.contains(name)) {
                toolkit.removeTool(name);
            }
        }
        return toolkit;
    }
}
