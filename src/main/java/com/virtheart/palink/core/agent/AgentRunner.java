package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.AgentTask;

/**
 * "执行一个任务"的口子。
 *
 * <p>为什么要有这一层：轮询器不该知道模型、沙盒、会话这些细节，它只负责"领取—执行—收尾"。
 * 实现是 {@code AgentReplyService}（Task 9 改造）→ Task 15 之后变成"带工具跑一轮 ReAct"。
 */
@FunctionalInterface
public interface AgentRunner {

    /**
     * 执行任务。抛出的任何异常由轮询器记成任务失败原因，不会吞掉。
     *
     * @param task 已置 RUNNING 的任务行
     */
    void run(AgentTask task);
}
