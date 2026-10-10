package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Agent 任务，对应表 cue_task。
 *
 * <p>存在的理由只有一句：同一 Agent 的任务必须排队串行，而沙盒是 Agent 的独占资源（spec §4）。
 * 改之前的 {@code AgentReplyService} 是"来消息就 submit 进 4 线程池"，两条消息并发到达就有两个线程
 * 同时抢同一个 Agent 的那一个沙盒；排队挪进这张表之后，串行由 {@code uk_agent_running} 判。
 */
@Data
@TableName("cue_task")
public class AgentTask {

    /** 任务 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 执行者。 */
    private Long agentId;

    /** 归属用户。 */
    private Long userId;

    /** Mongo 会话 id。 */
    private String conversationId;

    /**
     * 触发源，取值见 {@link com.virtheart.palink.core.agent.TaskTrigger}（USER / TIMER / WEBHOOK / CONFIRM）。
     * 列名带 _type 是因为裸词 trigger 是 MySQL 关键字。
     */
    private String triggerType;

    /** 状态，见 {@code TaskStates}。 */
    private String status;

    /**
     * RUNNING 标记，数据库生成列，只读。
     *
     * <p>三种 NEVER 策略不是保险丝而是必需：这一列由 status 与 deleted 推导，
     * 写它 MySQL 直接报"Generated column can not be set in this context"。
     * {@code uk_agent_running} 建在 (agent_id, running_flag) 上，同 Agent 第二条 RUNNING 撞唯一键。
     */
    @TableField(value = "running_flag", insertStrategy = FieldStrategy.NEVER,
        updateStrategy = FieldStrategy.NEVER, whereStrategy = FieldStrategy.NEVER)
    @JsonIgnore
    private Integer runningFlag;

    /**
     * 入队排序键，取触发消息的 seq（队列按它升序领取，所以它必须是会话内可比的数）。
     * CONFIRM 任务取的是<b>那张卡片消息</b>的 seq，不是 {@link #pendingConfirmId}——解释在
     * {@code TaskQueue#enqueueConfirm}。
     */
    private Long seq;

    /** CONFIRM 任务挂的那条未决授权 id；其余触发源为 null。 */
    private Long pendingConfirmId;

    /** 失败原因摘要，空串表示没有失败。 */
    private String error;

    /** 开始执行时刻。 */
    private LocalDateTime startTime;

    /** 结束时刻。 */
    private LocalDateTime endTime;

    /** 创建时间，MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /** 更新时间，MySQL ON UPDATE 维护。 */
    private LocalDateTime updateTime;

    /** 逻辑删除标记。 */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
