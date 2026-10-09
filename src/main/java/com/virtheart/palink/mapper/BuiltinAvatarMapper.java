package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.BuiltinAvatar;
import org.apache.ibatis.annotations.Mapper;

/**
 * 内置默认头像表 Mapper，只有单表读写。
 *
 * @see com.virtheart.palink.entity.BuiltinAvatar
 */
@Mapper
public interface BuiltinAvatarMapper extends MPJBaseMapper<BuiltinAvatar> {
}
