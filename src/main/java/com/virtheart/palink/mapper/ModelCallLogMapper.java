package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.ModelCallLog;
import org.apache.ibatis.annotations.Mapper;

/**
 * cue_model_call_log 的数据访问面。
 *
 * <p>这张表没有 deleted 列，所以不会被逻辑删除条件影响；统计一律查询时聚合，不建汇总表。
 */
@Mapper
public interface ModelCallLogMapper extends MPJBaseMapper<ModelCallLog> {
}
