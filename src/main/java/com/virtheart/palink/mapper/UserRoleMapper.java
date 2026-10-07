package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.UserRole;
import org.apache.ibatis.annotations.Mapper;

/**
 * 用户-角色关系表 Mapper。
 *
 * <p>这张表没有逻辑删除，removeById / deleteByMap 就是真删；
 * 查某人有哪些角色、某角色 under 哪些人都用条件构造器走 uk_user_role 与 idx_role_id。
 */
@Mapper
public interface UserRoleMapper extends MPJBaseMapper<UserRole> {
}
