package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户实体，对应表 cue_user。
 *
 * <p>多租户数据隔离的归属根：PA联界 智能体、CloudPC、资料库文件都通过 user_id 挂到这张表，
 * 任何跨用户访问都应在此实体之上做校验，而不是依赖前端传入的标识。
 */
@Data
@TableName("cue_user")
public class User {

    /**
     * 用户 ID，数据库自增。
     *
     * <p>显式声明 {@link IdType#AUTO}：MyBatis-Plus 全局默认主键策略是 ASSIGN_ID（雪花），
     * 不覆盖会把 19 位雪花 ID 塞进 AUTO_INCREMENT 列。
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 登录名，全表唯一（uk_username）。 */
    private String username;

    /**
     * 密码散列（BCrypt），绝不存明文。
     *
     * <p>标注 {@link JsonIgnore}，避免用户对象被序列化到接口响应时把散列带出去。
     */
    @JsonIgnore
    private String password;

    private String nickname;

    /**
     * 头像：本桶的对象 key（{@code users/{userId}/…}），不是地址——桶私有，能打开的链接带签名且会过期，
     * 只该出现在响应的 {@code avatar} 字段里，落库就是埋一颗定时失效的数据。
     *
     * <p>列 NOT NULL，但<b>空串是合法值，含义是"还没有头像"</b>：注册时没带 key 就由
     * {@code DefaultAvatar} 按用户名生成一张，取不到第三方则留空（读取侧展成 null，端上退回首字占位）。
     * 客户端传值时的校验见 {@code ObjectKeys}。
     */
    private String avatar;

    /** 邮箱，唯一且可空（uk_email）；唯一索引允许多个 NULL，未填邮箱的用户之间不冲突。 */
    private String email;

    /** 手机号，唯一且可空（uk_phone）。 */
    private String phone;

    /**
     * 账号状态：1 启用，0 禁用。
     *
     * <p>与 {@link #deleted} 是两件事：禁用是业务状态、可逆、审计里仍应看到该账号；
     * 逻辑删除是数据不再可见。合并成一列会让"封号"和"删号"说不清。
     */
    private Integer status;

    /** 最近一次登录成功的时间。 */
    private LocalDateTime lastLoginTime;

    /**
     * 创建时间，由 MySQL 的 DEFAULT CURRENT_TIMESTAMP(3) 维护，业务代码不要赋值。
     *
     * <p>MyBatis-Plus 默认按 NOT_NULL 策略拼 INSERT，字段为 null 时该列不出现在语句里，
     * 数据库默认值因此生效。
     */
    private LocalDateTime createTime;

    /** 更新时间，由 MySQL 的 ON UPDATE CURRENT_TIMESTAMP(3) 自动维护。 */
    private LocalDateTime updateTime;

    /**
     * 逻辑删除标记：0 正常，1 已删除。
     *
     * <p>{@link TableLogic} 生效后，BaseMapper 与 IService 的查询会自动追加 deleted = 0，
     * removeById 等操作改写为 UPDATE，物理行仍保留以支撑历史任务与审计日志。
     */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
