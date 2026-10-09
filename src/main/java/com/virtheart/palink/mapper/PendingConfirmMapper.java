package com.virtheart.palink.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.virtheart.palink.entity.PendingConfirm;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * 未决授权账本。
 *
 * <p>状态流转只走 {@link #toTerminal}这一条带前置条件的 UPDATE：读出来判完再写回去是两套时序，
 * 用户连点两次、回收器与用户同时动手，都会从"看起来安全"的读-改-写里漏出去。
 */
@Mapper
public interface PendingConfirmMapper extends BaseMapper<PendingConfirm> {

    /**
     * PENDING → 终态。
     *
     * @param id     记录 id
     * @param to     目标状态（ALLOWED / DENIED / EXPIRED）
     * @param at     终态时刻，写进 update_time 之外还要给卡片消息用
     * @return 影响行数；0 表示它已经不在 PENDING 了（重复点、或回收器抢先）
     */
    @Update("UPDATE cue_pending_confirm SET status = #{to}, update_time = #{at} "
        + "WHERE id = #{id} AND status = 'PENDING' AND deleted = 0")
    int toTerminal(@Param("id") Long id, @Param("to") String to, @Param("at") LocalDateTime at);
}
