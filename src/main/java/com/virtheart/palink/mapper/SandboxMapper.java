package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.Sandbox;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 沙盒账本 Mapper。
 *
 * <p>查"这个 Agent 的活沙盒"用生成列 {@code active_flag = 1} 而不是枚举 state：
 * 生成列是唯一键的一部分，用它查就等价于查唯一键管着的那批行，不会出现两边判据不同步。
 *
 * <p>手写 SQL 的逻辑删除条件：{@code @TableLogic} 只改写 MP 自己生成的语句与 Wrapper 查询，这里得自己带。
 * 五条按 {@code active_flag = 1} 收的语句不必再写 {@code deleted = 0}——生成列的表达式就是
 * {@code state IN (非终态) AND deleted = 0}，被逻辑删除的行 active_flag 已是 NULL、根本进不来；
 * {@link #transition} 不同：它收的是调用方给的那个前置状态，不预设起点一定在非终态里，
 * 也就不能靠生成列替它挡掉已删除的行——{@code deleted = 0} 得明写在 WHERE 里。
 */
@Mapper
public interface SandboxMapper extends MPJBaseMapper<Sandbox> {

    /**
     * @param agentId Agent id
     * @return 该 Agent 当前非终态沙盒，没有则 null（最多一条，由 uk_agent_active 保证）
     */
    @Select("SELECT * FROM cue_sandbox WHERE agent_id = #{agentId} AND active_flag = 1 LIMIT 1")
    Sandbox selectActiveByAgent(@Param("agentId") Long agentId);

    /**
     * 某集群非终态沙盒占用的资源合计。
     *
     * @param connCode 集群业务码
     * @return 合计；没有行时两列都是 0（COALESCE 兜住，别让 null 变成 NPE）
     */
    @Select("SELECT COALESCE(SUM(cpu_millis), 0) AS cpu_millis, COALESCE(SUM(memory_mb), 0) AS memory_mb "
        + "FROM cue_sandbox WHERE conn_code = #{connCode} AND active_flag = 1")
    UsageRow sumActiveUsage(@Param("connCode") String connCode);

    /**
     * 顺延回收时刻（每次工具调用续一次）。
     *
     * @param id        沙盒 id
     * @param expiresAt 新的回收时刻
     * @return 影响行数；0 表示它已经进终态了
     */
    @Update("UPDATE cue_sandbox SET expires_at = #{expiresAt} WHERE id = #{id} AND active_flag = 1")
    int renewExpiresAt(@Param("id") Long id, @Param("expiresAt") LocalDateTime expiresAt);

    /**
     * 状态迁移，带前置状态条件——并发迁移时只有先到的一方改得动。
     *
     * <p>合法边只有 {@code RESERVED→STARTING→RUNNING→RELEASING} 这条前进链、"任一非终态→FAILED/LOST"，
     * 以及 {@code STARTING→RELEASING} 这一条<b>由 spec §3.3 授权的停档边</b>（Ruling 41：建 Pod 结果未知时
     * 留住非终态行交回收器按 {@code pod_name} 对账；同一句 {@code transition} 也用于
     * {@code release()} 从 RESERVED/STARTING 那一行岔进"停"这一档）：
     * 这条 SQL 只比对 {@code from}，不审查 {@code to}，所以 {@code RELEASED→RUNNING} 它照样改得动
     * （那会复活一行带着 {@code released_at} 的死沙盒），{@code markTerminal} 同样不要求 {@code to} 是终态——
     * 两道都由调用方（Task 13 的生命周期）自己守，因为 MySQL 会按新 state 重算 active_flag，
     * 1:1 的不变量不会被这种调用破坏，坏掉的只是这一行自己的历史。
     *
     * @param id         沙盒 id
     * @param from       期望的当前状态
     * @param to         目标状态
     * @param stopReason 原因，可为空串
     * @return 影响行数；0 表示状态已被别处改走
     */
    @Update("UPDATE cue_sandbox SET state = #{to}, stop_reason = #{stopReason} "
        + "WHERE id = #{id} AND state = #{from} AND deleted = 0")
    int transition(@Param("id") Long id, @Param("from") String from, @Param("to") String to,
                   @Param("stopReason") String stopReason);

    /**
     * 进终态并打时刻。
     *
     * @param id         沙盒 id
     * @param to         终态
     * @param stopReason 原因
     * @return 影响行数
     */
    @Update("UPDATE cue_sandbox SET state = #{to}, stop_reason = #{stopReason}, released_at = NOW(3) "
        + "WHERE id = #{id} AND active_flag = 1")
    int markTerminal(@Param("id") Long id, @Param("to") String to, @Param("stopReason") String stopReason);

    /**
     * 非终态沙盒按状态分组计数（回收器与观测用）。
     *
     * @return 每行含 state 与 cnt
     */
    @Select("SELECT state, COUNT(*) AS cnt FROM cue_sandbox WHERE active_flag = 1 GROUP BY state")
    List<StateCount> countActiveByState();

    /**
     * @param state 状态
     * @param cnt   条数
     */
    record StateCount(String state, Long cnt) {
    }

    /**
     * @param cpuMillis 合计毫核
     * @param memoryMb  合计 MB
     */
    record UsageRow(Long cpuMillis, Long memoryMb) {
    }
}
