package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.ModelConfig;
import org.apache.ibatis.annotations.Mapper;

/**
 * 模型配置表 Mapper。
 *
 * <p>候选集要连着把密钥一起取出来（一次调用只该查一次库），所以这里用 MPJ 的联表能力，
 * 不拆成"先查配置再逐行查密钥"的 N+1。
 */
@Mapper
public interface ModelConfigMapper extends MPJBaseMapper<ModelConfig> {
}
