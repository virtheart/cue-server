package com.virtheart.palink.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.virtheart.palink.entity.PendingConfirm;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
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

    /**
     * 按框架那次调用的 id 问一句"这张卡是不是已经开过"。
     *
     * <p>为什么不写成 {@code selectOne(lambdaQuery().eq(getToolCallId, …))}：这一问与
     * {@code AgentReplyService#resume} 那一问（按 id + userId 读账本）在单测层共用同一个
     * {@code selectOne(any())} 桩，Mockito 看不出 wrapper 里的条件（MyBatis-Plus 延迟绑定，
     * Task 5 / Task 8 撞的是同一面墙），于是"按什么键问"这件事一条断言都钉不住。
     * 分开一个方法名之后，测试能钉住<b>递给它的就是这次调用的 id</b>（换个参数就红）；
     * 至于那个参数落进 SQL 之后走的是 {@code tool_call_id} 那一列，仍然是真库那道账（Task 11）。
     *
     * <p>{@code deleted = 0} 必须自己写：裸 {@code @Select} 绕过了 MyBatis-Plus 的逻辑删除注入
     * （与 {@link #toTerminal} 同一个道理）。本仓从不对这张表 deleteById（V3 的 {@code uk_tool_call}
     * 是裸唯一键，标删后再插同一个 tool_call_id 会直接撞键），作废一律走 status。
     *
     * @param toolCallId 框架的 {@code ToolUseBlock.id}，即 {@code uk_tool_call} 那一列
     * @return 已经为这次调用落过账的那一行；没落过时返回 {@code null}
     */
    @Select("SELECT * FROM cue_pending_confirm WHERE tool_call_id = #{toolCallId} AND deleted = 0 LIMIT 1")
    PendingConfirm selectByToolCallId(@Param("toolCallId") String toolCallId);
}
