package com.virtheart.palink.core.agent;

/**
 * 一次工具调用的归属上下文：谁在调、哪个 Agent、哪个任务、哪个会话。
 *
 * <p>它走构造注入（每个任务一个 {@code SandboxTools} 实例），不走参数注入：
 * 探针已经证实过无 {@code @ToolParam} 的自定义 POJO 参数会推出 properties={} 的零参数 schema，
 * 而把它从 RuntimeContext 取这条依赖框架的注入约定。构造注入不需要任何约定，
 * 也不给模型留伪造身份的机会。
 *
 * @param agentId        执行者
 * @param userId         归属用户
 * @param taskId         本次 cue_task.id
 * @param conversationId 会话，回写消息时用
 */
public record SandboxCallContext(Long agentId, Long userId, Long taskId, String conversationId) {
}
