package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.AgentTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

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

    /** error 列宽 512，截到 500 留出余量（不追加省略标记，标记本身也要占长度）。 */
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
        task.setTriggerType(TaskTrigger.USER);
        task.setStatus(TaskStates.QUEUED);
        task.setSeq(seq);
        task.setError("");
        taskMapper.insert(task);
        log.debug("任务入队 id={} agent={} seq={}", task.getId(), agentId, seq);
        return task;
    }

    /**
     * 入队一次"把挂起的调用跑完"。
     *
     * <p><b>seq 由调用方给，不取 {@code row.getId()}</b>：{@code seq} 就是排队键
     * （{@code AgentTaskMapper.selectClaimableId} 取的是 seq 最小的那条 QUEUED），而
     * {@code cue_pending_confirm.id} 是全库自增、消息 seq 是按会话自增，两个空间没有可比性。
     * 拿 id 当 seq，恢复任务可能排到这条会话已有任务之后，而普通回合开始前会先按
     * (userId, sessionId) 清一次会话状态槽（{@code AgentReplyService.run}）——清在前、恢复在后，
     * 被挂起的 ASKING 态就被抹了，用户点的那次"同意"永远送不回去。
     *
     * <p>传进来的必须是<b>那张卡片消息自己的 seq</b>：恢复任务于是正好排在"卡片那一刻"，
     * 卡片之后到的新消息排在它之后——这正是审批应有的顺序，而不是"排到队尾"。
     *
     * @param row 已改成 ALLOWED / DENIED 的那条
     * @param seq 那张卡片消息的 seq，作排队键
     * @return 落库的任务行
     */
    public AgentTask enqueueConfirm(PendingConfirm row, long seq) {
        AgentTask task = new AgentTask();
        task.setAgentId(row.getAgentId());
        task.setUserId(row.getUserId());
        task.setConversationId(row.getConversationId());
        task.setTriggerType(TaskTrigger.CONFIRM);
        task.setStatus(TaskStates.QUEUED);
        task.setSeq(seq);
        task.setPendingConfirmId(row.getId());
        // error 与 enqueue 同样给空串而不是留 null：那列 NOT NULL，而 MyBatis-Plus 把 null 字段
        // 整个从 INSERT 里省掉，等于给默认值下注。start/end/create/update 都交给库的默认值，
        // 两边各设什么必须和 enqueue 一致，否则 CONFIRM 行的形状就和 USER 行不一样。
        task.setError("");
        taskMapper.insert(task);
        log.debug("恢复任务入队 id={} agent={} pending={} seq={}",
            task.getId(), row.getAgentId(), row.getId(), seq);
        return task;
    }

    /**
     * 领取一条可执行的任务并置 RUNNING。
     *
     * <p>{@code REQUIRES_NEW} 不是讲究而是必需：领取协议是"锁定读 → UPDATE → 回读"三步，
     * 没有事务时每条语句各自 autocommit，那条 {@code FOR UPDATE SKIP LOCKED} 在语句返回的瞬间
     * 就把锁放掉了 —— 锁既然不存在，SKIP LOCKED 谁也跳不过去，spec §4 靠它做的"多实例不把两个
     * 任务派给同一 Agent"就只剩唯一键一层。用 REQUIRES_NEW 而不是 REQUIRED 也是同一件事：
     * 万一哪天有人在外层事务里调 claim，正忙那条路的 1062 会变成 InnoDB 锁等待（1205），
     * 而 1205 映射的是 CannotAcquireLockException，本方法不接 —— 一次正常排队就成了一场异常风暴。
     *
     * <p>事务只包这三步，**绝不把执行包进去**：runner 要跑几十秒，那会把一段事务连同锁挂在那里。
     *
     * @return 领取成功的任务；没有可领取的返回 null
     * @throws org.springframework.dao.DataAccessException 数据库本身出错（这与"领不到"是两件事）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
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
        // 被别人抢先：这条已经被别的服务实例置成 RUNNING 了
        if (taken == 0) {
            return null;
        }
        AgentTask claimed = taskMapper.selectById(id);
        if (claimed == null) {
            // 槽位已经占了却回读不到行：就地写终态，别让这一行永远停在 RUNNING 占住这个 Agent
            log.warn("任务 id={} 领取后回读不到行，就地标失败", id);
            taskMapper.finish(id, TaskStates.FAILED, "领取后回读失败");
            return null;
        }
        return claimed;
    }

    /**
     * 标成功。
     *
     * @param id 任务 id
     */
    public void succeed(Long id) {
        settle(taskMapper.finish(id, TaskStates.SUCCEEDED, ""), id, TaskStates.SUCCEEDED);
    }

    /**
     * finish 带 {@code status = 'RUNNING'} 前置条件，返回 0 就意味着"收尾落在一条已经不是 RUNNING 的行上"——
     * 那正是领取后回读那种孤儿留下的唯一痕迹，别把它默默丢掉。
     *
     * @param rows   受影响行数
     * @param id     任务 id
     * @param status 想写成的终态
     */
    private void settle(int rows, Long id, String status) {
        if (rows == 0) {
            log.warn("任务 id={} 收尾没落在 RUNNING 行上（想写成 {}）：它可能已被回收或重复收尾", id, status);
        }
    }

    /**
     * 标失败。
     *
     * @param id     任务 id
     * @param reason 原因摘要，超 500 字符截断
     */
    public void fail(Long id, String reason) {
        String text = reason == null ? "" : reason;
        settle(taskMapper.finish(id, TaskStates.FAILED, truncate(text)), id, TaskStates.FAILED);
    }

    /**
     * 按字符数截到 {@code ERROR_MAX}：列是 VARCHAR(512)，MySQL 按字符计，留出的余量给多字节与换行。
     *
     * @param text 原文，可为空串
     * @return 截断后的串
     */
    private static String truncate(String text) {
        return text.length() > ERROR_MAX ? text.substring(0, ERROR_MAX) : text;
    }
}
