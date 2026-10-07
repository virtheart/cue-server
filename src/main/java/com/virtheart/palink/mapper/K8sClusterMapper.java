package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.K8sCluster;
import org.apache.ibatis.annotations.Mapper;

/**
 * 集群注册表 Mapper。
 *
 * <p>单表读写；用 {@link MPJBaseMapper} 与其余 Mapper 保持一致，调度审计要联沙盒表时不必换基类。
 */
@Mapper
public interface K8sClusterMapper extends MPJBaseMapper<K8sCluster> {
}
