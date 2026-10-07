package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 智能体实例，对应表 cue_agent。
 *
 * <p>归属根是 {@link #userId}：一个用户建多个智能体，彼此的记忆与数据不互通，
 * 所以任何一条读写都要带着它，不能只按 {@link #id} 查——那等于允许猜到 id 就读别人的东西。
 */
@Data
@TableName("cue_agent")
public class Agent {

    /** 智能体 ID，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 归属用户 ID，指向 cue_user.id。创建后不可转移。 */
    private Long userId;

    /** 名称，同一用户下可重名（产品未要求互斥）。 */
    private String name;

    /**
     * 头像：本桶的对象 key（{@code users/{userId}/…}），不是地址——"对象 key 或应用内路径"那种旧形态
     * 已经被 {@code AvatarKeys} 从写入侧排除，对外展示时由服务端展成 URL。
     *
     * <p>存引用而不是存二进制——列表页要一次拉几十行，图片本身走桶的公有直链取（桶已放开匿名 GetObject，
     * 不是临时签名）。列 NOT NULL，回填完成前的历史行里仍可能是整条外链。
     */
    private String avatar;

    /** 系统提示词，决定这个智能体的角色设定。 */
    private String systemPrompt;

    /** 工具白名单，逗号分隔；为空表示不限制。 */
    private String toolsAllow;

    /** 工具黑名单，逗号分隔，优先级高于白名单。 */
    private String toolsDeny;

    /**
     * 状态：CREATED 已创建、RUNNING 运行中、SUSPENDED 已挂起、BANNED 已封禁。
     *
     * <p>BANNED 由平台侧置位，不是用户能改的状态：封禁期间这条实例禁止修改与删除，
     * 免得被处置的人把现场抹掉。删除是另一件事，看 deleted。
     */
    private String status;

    /** 创建时间，由 MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /** 更新时间，由 MySQL 的 ON UPDATE 自动维护。 */
    private LocalDateTime updateTime;

    /** 逻辑删除标记：0 正常，1 已删除。查询自动追加 deleted = 0。 */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
