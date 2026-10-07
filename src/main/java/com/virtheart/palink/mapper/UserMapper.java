package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.User;
import org.apache.ibatis.annotations.Mapper;

/**
 * 用户表 Mapper。
 *
 * <p>继承 {@link MPJBaseMapper}（MP 标准 CRUD + mybatis-plus-join 的联表方法） 即可获得 insert / updateById / selectById / selectList 等单表能力，
 * 无需手写 SQL；因为 {@link User} 上的 deleted 标注了 {@code @TableLogic}，这些方法会自动追加
 * deleted = 0 条件、并把删除改写为 UPDATE，物理行保留以支撑历史任务与审计日志。
 *
 * <p>本接口用 {@code @Mapper} 自身注册，因此启动类上不需要再加 {@code @MapperScan}。
 */
@Mapper
public interface UserMapper extends MPJBaseMapper<User> {
}
