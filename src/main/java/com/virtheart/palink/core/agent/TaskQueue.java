package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.mapper.AgentTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/**
 * 任务队列的门面：入队、领取、收尾。
 *
 * <p>它替代的是"来消息就往线程池 submit"那个写法：那条路上并发度由线程池决定，
 * 而沙盒的 1:1 由数据库唯一键决定，两边不是一回事，1:1 会被两个线程同时抢。
 *
 * <p>领不到就安静返回 null（不报错、不重试）：没有候选、该 Agent 正忙、被别人抢先——
 * 这三种都是正常排队，不是异常。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskQueue {

    /** error 列宽 512，留 12 给截断标记与余量。 */
    private static final int ERROR_MAX = 500;

    private final AgentTaskMapper taskMapper;

    /**
     * 入队一次回复任务。
     *
     * @param agentId        执行者
     * @param userId         归属用户
     * @param conversationId Mongo 会话 id
     * @param seq            触发消息的 seq，同时是排队顺序
     * @return 落库的任务行
     */
    public AgentTask enqueue(Long agentId, Long userId, String conversationId, long seq) {
        AgentTask task = new AgentTask();
        task.setAgentId(agentId);
        task.setUserId(userId);
        task.setConversationId(conversationId);
        task.setTriggerType("USER");
        task.setStatus(TaskStates.QUEUED);
        task.setSeq(seq);
        task.setError("");
        taskMapper.insert(task);
        log.debug("任务入队 id={} agent={} seq={}", task.getId(), agentId, seq);
        return task;
    }

    /**
     * 领取一条可执行的任务并置 RUNNING。
     *
     * @return 领取成功的任务；没有可领取的返回 null
     */
    public AgentTask claim() {
        Long id = taskMapper.selectClaimableId();
        if (id == null) {
            return null;
        }
        int taken;
        try {
            taken = taskMapper.markRunning(id);
        }
        catch (DuplicateKeyException ex) {
            // uk_agent_running：该 Agent 已有 RUNNING 任务，这条继续在队列里排队
            log.debug("任务 id={} 的 Agent 正忙，留在队列", id);
            return null;
        }
        if (taken == 0) {
            return null;        // 被别人抢先
        }
        return taskMapper.selectById(id);
    }

    /**
     * 标成功。
     *
     * @param id 任务 id
     */
    public void succeed(Long id) {
        taskMapper.finish(id, TaskStates.SUCCEEDED, "");
    }

    /**
     * 标失败。
     *
     * @param id     任务 id
     * @param reason 原因摘要，超 500 字符截断
     */
    public void fail(Long id, String reason) {
        String text = reason == null ? "" : reason;
        taskMapper.finish(id, TaskStates.FAILED, text.length() > ERROR_MAX ? text.substring(0, ERROR_MAX) : text);
    }
}
