package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.Role;
import org.apache.ibatis.annotations.Mapper;

/**
 * 角色表 Mapper。
 *
 * <p>{@link MPJBaseMapper} = MP 的标准 CRUD 加上 mybatis-plus-join 的联表方法，
 * 所以"某人有哪些启用角色"这类查询不必再写 XML 或另建一个 Service。
 *
 * <p>{@link Role} 上的 deleted 标了 {@code @TableLogic}，查询会自动追加 deleted = 0；
 * 但 status = 0（禁用）不在自动条件里，需要调用方自己带上。
 */
@Mapper
public interface RoleMapper extends MPJBaseMapper<Role> {
}
