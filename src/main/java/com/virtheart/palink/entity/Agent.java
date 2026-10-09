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
     * 头像：本桶的对象 key（用户自传的 {@code users/{userId}/…}，或平台内置的 {@code system/avatars/…}），
     * 不是地址——"对象 key 或应用内路径"那种旧形态已经被 {@code ObjectKeys} 从写入侧排除。
     *
     * <p>存引用而不是存地址：桶是私有的，能打开的链接带签名且会过期，落库就是埋一颗定时失效的数据。
     * 展示时由服务端在出口现签（{@code AvatarView}）。列 NOT NULL，空串=还没有头像。
     */
    private String avatar;

    /** 系统提示词，决定这个智能体的角色设定。 */
    private String systemPrompt;

    /**
     * 性别：MALE / FEMALE / UNKNOWN。
     *
     * <p>列 NOT NULL 带默认值，所以"没填"和"未知"只有 UNKNOWN 一种写法——留 NULL 就是让每个读的人
     * 各自决定怎么解释空（spec §1.1 决定 1）。
     */
    private String gender;

    /** 年纪（岁）。NULL=未设定；0 是有意义的岁数，不拿它当哨兵。 */
    private Integer age;

    /** 人格描述，进系统提示词的那一段（{@code PersonaPrompt}）。 */
    private String persona;

    /** 喜好，逗号分隔；空串=没有，与 {@code avatar} 同（{@code toolsAllow} 本身可空，不是一形）。 */
    private String likes;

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
