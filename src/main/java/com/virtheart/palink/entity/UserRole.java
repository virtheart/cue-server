package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户与角色的授予关系，对应表 cue_user_role。
 *
 * <p>刻意不标 {@code @TableLogic}：授予/撤销就是插入与物理删除。留 deleted 会让撤销留下旧行，
 * 重新授予时要么撞 uk_user_role 唯一键、要么被历史脏数据命中；"谁在什么时候授的"由审计日志承担。
 */
@Data
@TableName("cue_user_role")
public class UserRole {

    /** 主键，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 指向 {@code cue_user.id}。 */
    @TableField("user_id")
    private Long userId;

    /** 指向 {@code cue_role.id}。 */
    @TableField("role_id")
    private Long roleId;

    /** 授予时间，由 MySQL 默认值维护。 */
    private LocalDateTime createTime;
}
