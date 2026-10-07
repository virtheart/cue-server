package com.virtheart.palink.entity.vo;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 角色列表行：cue_role 的展示字段加上"当前有多少人被授了这个角色"。
 *
 * <p>用 class 而不是 record：这个对象是 mybatis-plus-join 的 {@code selectJoinPage} 直接映射的目标，
 * MyBatis 需要写属性才能填充；record 只能靠构造器注入，映射不上就是一行空值。
 *
 * <p>不含 deleted——逻辑删除位是实现细节，被查出来的行本来就都是 deleted = 0。
 */
@Data
public class RoleVO {

    /** 角色 ID */
    private Long id;

    /** 角色标识，Sa-Token 比对的就是它 */
    private String code;

    /** 界面展示的中文名 */
    private String name;

    /** 备注，可为空 */
    private String remark;

    /** 状态：1 启用，0 禁用 */
    private Integer status;

    private LocalDateTime createTime;

    /** 被授予该角色的用户数，来自关联表 COUNT，非数据库列 */
    private Long userCount;
}
