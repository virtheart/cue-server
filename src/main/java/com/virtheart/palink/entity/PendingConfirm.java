package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一条未决的授权请求，对应表 cue_pending_confirm。
 *
 * <p>为什么要有这张表而不是只看会话里那条卡片消息：三件事都需要按索引问——
 * "这个工具有没有已答过的"（{@code uk_tool_call} 顺带做幂等）、"这条会话有没有挂着没点"
 * （新消息入队前要先作废它）、"哪些挂过 30 分钟了"（回收器）。
 *
 * <p>{@link #proposed} 存的是整个 {@code ToolUseBlock} 的 JSON 而不是"参数"：
 * 框架恢复时按 {@code ToolUseBlock.id} 配对，只存参数就回不去。
 */
@Data
@TableName("cue_pending_confirm")
public class PendingConfirm {

    /** 待确认记录 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** Mongo 会话 id。 */
    private String conversationId;

    /** 提议改自己设定的 Agent。 */
    private Long agentId;

    /** 会话归属人，只有他能点。 */
    private Long userId;

    /** 框架的 {@code ToolUseBlock.id}，应答按它配对。 */
    private String toolCallId;

    /** 被挂起的工具名。 */
    private String toolName;

    /** 整个 ToolUseBlock 的 JSON（id + name + input）。 */
    private String proposed;

    /** 那条卡片消息的 Mongo id。 */
    private String messageId;

    /** PENDING / ALLOWED / DENIED / EXPIRED，见 {@code ConfirmStates}。 */
    private String status;

    /** 过期时刻。 */
    private LocalDateTime expiresAt;

    /** 创建时间，MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /** 更新时间，MySQL ON UPDATE 维护。 */
    private LocalDateTime updateTime;

    /** 逻辑删除标记。 */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
