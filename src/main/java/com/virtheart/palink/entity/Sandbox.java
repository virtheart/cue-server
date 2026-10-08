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
 * Agent 沙盒，对应表 cue_sandbox。
 *
 * <p>这一行就是配额本体：uk_agent_active(agent_id, active_flag) 让同一个 Agent 在数据库层
 * 只能有一条非终态记录。配额不是代码里的 if——两个线程同时抢，只有一个能插进去，
 * 这一点由 SandboxConstraintTest 在真库上钉住。
 */
@Data
@TableName("cue_sandbox")
public class Sandbox {

    /** 沙盒 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 归属 Agent。 */
    private Long agentId;

    /** 归属用户。 */
    private Long userId;

    /** 建它/最后使用它的任务。 */
    private Long taskId;

    /** 所在集群业务码。 */
    private String connCode;

    /** Pod 命名空间。 */
    private String namespace;

    /** Pod 名。 */
    private String podName;

    /** Pod UID，对账用；没建成功时是空串。 */
    private String podUid;

    /** 档位名。 */
    private String profile;

    /** 建时镜像。 */
    private String image;

    /** 实配 CPU 毫核。 */
    private Integer cpuMillis;

    /** 实配内存 MB。 */
    private Integer memoryMb;

    /** 状态，见 {@code SandboxStates}。 */
    private String state;

    /**
     * 非终态标记，数据库生成列，只读。
     *
     * <p>三种 NEVER 策略都是必需：这一列由 state 与 deleted 推导，写它会被 MySQL 拒掉。
     */
    @TableField(value = "active_flag", insertStrategy = FieldStrategy.NEVER,
        updateStrategy = FieldStrategy.NEVER, whereStrategy = FieldStrategy.NEVER)
    @JsonIgnore
    private Integer activeFlag;

    /** 兜底回收时刻。 */
    private LocalDateTime expiresAt;

    /**
     * 停止原因。判断"是否正常停止"的权威信号是<b>终态 {@code RELEASED}</b>（连带 {@code released_at}
     * 已落），不是这一列空不空：回收器 {@code SandboxReaper.preserve()} 会刻意把空串改写成自己那句叙述，
     * 而那条非空叙述正是"调用方的 {@code finally} 没跑成"的唯一证据。
     */
    private String stopReason;

    /** 进入终态的时刻。 */
    private LocalDateTime releasedAt;

    /** 创建时间，MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /** 更新时间，MySQL ON UPDATE 维护。 */
    private LocalDateTime updateTime;

    /** 逻辑删除标记。 */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
