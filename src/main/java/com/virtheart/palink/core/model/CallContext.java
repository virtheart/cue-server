package com.virtheart.palink.core.model;

/**
 * 一次模型调用的归属上下文，随日志一起写进 cue_model_call_log。
 *
 * <p>这些值必须由调用方显式带进来：写日志常发生在 Reactor 工作线程上，
 * 依赖请求线程上下文自动填充的字段在那里是空的。
 *
 * @param userId         发起调用的用户，统计的第一维度
 * @param agentId        归属智能体，非 Agent 链路可为 null
 * @param conversationId 会话标识，无会话上下文可为 null
 * @param messageId      触发本次调用的消息，可为 null
 * @param scene          调用用途，如 AGENT_RUN、PROBE
 */
public record CallContext(Long userId, Long agentId, String conversationId, String messageId, String scene) {
}
