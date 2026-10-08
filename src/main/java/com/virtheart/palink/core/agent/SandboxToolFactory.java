package com.virtheart.palink.core.agent;

import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.entity.Agent;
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

    /** 四个工具名，白名单按它们过滤。 */
    private static final List<String> TOOL_NAMES = List.of(
        "sandbox_exec", "sandbox_write_file", "sandbox_read_file", "sandbox_list_files");

    private final SandboxLifecycle lifecycle;

    /**
     * @param agent   智能体行（提供 tools_allow / tools_deny）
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
