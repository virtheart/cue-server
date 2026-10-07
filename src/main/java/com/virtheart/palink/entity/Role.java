package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 角色实体，对应表 cue_role。
 *
 * <p>权限判断只认 {@link #code}（Sa-Token 的 {@code StpInterface} 返回的就是它），
 * {@link #name} 是给界面看的中文名——改名不该让已有的角色校验失效。
 */
@Data
@TableName("cue_role")
public class Role {

    /**
     * 角色 ID，数据库自增。
     *
     * <p>显式 {@link IdType#AUTO} 抵掉 MyBatis-Plus 默认的雪花 ASSIGN_ID。
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 角色标识，全表唯一（uk_code），如 admin、user。 */
    private String code;

    /** 角色名称，界面展示用。 */
    private String name;

    private String remark;

    /**
     * 状态：1 启用，0 禁用。
     *
     * <p>禁用不等于删除，也不会自动生效——查角色的地方必须带 status = 1，
     * 否则一个被禁用的角色仍然能通过 {@code @SaCheckRole}。
     */
    private Integer status;

    /** 创建时间，由 MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /** 更新时间，由 MySQL 的 ON UPDATE 维护。 */
    private LocalDateTime updateTime;

    /** 逻辑删除标记：0 正常，1 已删除。查询自动追加 deleted = 0。 */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
