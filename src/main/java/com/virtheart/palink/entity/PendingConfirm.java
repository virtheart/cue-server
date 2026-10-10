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

    /**
     * 那条卡片消息的 Mongo id；<b>空串 = 卡片消息还没落成</b>（{@code ConfirmService#openCard}
     * 先以空串插账本，消息落完再回填真 id；回填那一步自己失败时同样停在空串，而那次会话里是真有一张卡的）。
     * 停在空串的行点不动——{@code ConfirmService#decide} 把它按"确认请求不存在"退回。
     * 它和"卡片落成但没人点"的行一样，由 Task 10 的回收器按 {@code expires_at} 作废：
     * 回收器收的是<b>所有过期且仍 PENDING</b> 的行，不是只收空串的那些，别把触发条件建在空串上。
     * 这一列 NOT NULL 且没有默认值：账本行必须说得出它指向哪张卡片，所以"还没有"写成空串而不是 null
     * ——null 会被 MyBatis-Plus 整个从 INSERT 里省掉，真库上当场报错。
     */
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
