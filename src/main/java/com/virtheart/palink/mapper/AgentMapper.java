package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.Agent;
import org.apache.ibatis.annotations.Mapper;

/**
 * 智能体表 Mapper。
 *
 * <p>目前只有单表读写，用 {@link MPJBaseMapper} 是为了与其余 Mapper 保持一致——
 * 后面绑定云电脑、任务归属都要联表，届时不必换基类。
 *
 * <p>{@link Agent} 的 deleted 标了 {@code @TableLogic}，查询自动追加 deleted = 0。
 */
@Mapper
public interface AgentMapper extends MPJBaseMapper<Agent> {
}
