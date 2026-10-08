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
 * 九条按 {@code active_flag = 1} 收的语句（含回收器那四条扫描）不必再写 {@code deleted = 0}——生成列的表达式就是
 * {@code state IN (非终态) AND deleted = 0}，被逻辑删除的行 active_flag 已是 NULL、根本进不来；
 * {@link #transition} 不同：它收的是调用方给的那个前置状态，不预设起点一定在非终态里，
 * 也就不能靠生成列替它挡掉已删除的行——{@code deleted = 0} 得明写在 WHERE 里。
 *
 * <p>四条扫描的口径与 {@code uk_agent_active} 是同一句话（都走生成列），所以"回收器看不看得见这一行"
 * 与"这一行还占不占着这个 Agent 的额度"永远一致；扫描<b>不带 LIMIT</b>是刻意的：
 * 少收一行就等于那个 Agent 永久拿不到沙盒，一轮扫完再由 {@code SandboxReaper} 逐条隔离失败。
 *
 * <p>扫描交出的是一份<b>快照</b>，不是"此刻还成立"的保证：{@code SandboxReaper} 在删 Pod 之前会按 id
 * 重读一次（MyBatis-Plus 自带的 {@code selectById}，本接口<b>不</b>为它新增语句），
 * {@code state} 或 {@code expires_at} 与快照不一致就本轮不碰那一行（Ruling 57）。
 * 这里刻意<b>不</b>给回收器一条自带 {@code expires_at < NOW(3)} 的终态 UPDATE——那是在
 * {@link #markTerminal} 旁边造第二个真相，还得让 Task 16 的在库断言多覆盖一条语句。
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
     * 已过期但仍非终态的行：兜底回收的第一类。
     *
     * <p>读的是 {@code expires_at} 这一列而不是"行存在多久"——{@code renewExpiresAt} 每次工具调用都
     * 顺延它，所以"没被续期"就是"没人再用了"的唯一可见证据。
     *
     * @return 行列表
     */
    @Select("SELECT * FROM cue_sandbox WHERE active_flag = 1 AND expires_at < NOW(3)")
    List<Sandbox> selectExpired();

    /**
     * 占位/建 Pod 卡住超过阈值的行：真相是"起了个 RESERVED 而 Pod 永远没成功"。
     *
     * <p>阈值（{@code stuckThresholdSeconds}）由调用方（{@code SandboxReaper.stuckThresholdSeconds()}）
     * 在<b>唯一一处</b>算出来，是 <b>2 × 一次建立的最坏墙上时间</b>（默认 2 × 140 = 280 秒），两个项各有活儿：
     * <ul>
     *   <li><b>预算</b>（{@code SandboxLifecycle.startingBudgetSeconds}）= {@code waitReady} 的最坏墙上时间：
     *       就绪超时 + ready 之后的收敛窗口与一轮在途请求；</li>
     *   <li><b>那份 ×2</b> 盖的是 {@code createPod} <b>自己</b>的墙上时间（镜像排队、API Server 往返）——
     *       预算<b>不含</b>它，而这条 SQL 比的是 {@code create_time}，计时从 {@code reserve()} 插行那一刻就开始了。
     *       少给一份就会杀掉一次慢而合法的建立：另一条线程还在等 /healthz，Pod 已被删、行已收成 FAILED
     *       （Ruling 48）。</li>
     * </ul>
     * 抄一个常量（计划正文那个 10 分钟）也不对：网关调大收敛窗口而这里没跟着动时，回收器会在还在等
     * /healthz 的那一轮把行收掉，而 TTL 那条断言对两种数值都绿（同复核 M5 的口径）。间隔本身不加配置项。
     *
     * @param stuckThresholdSeconds 允许的最坏建沙盒墙上秒数，已经是两份预算
     * @return 行列表
     */
    @Select("SELECT * FROM cue_sandbox WHERE active_flag = 1 AND state IN ('RESERVED','STARTING') "
        + "AND create_time < NOW(3) - INTERVAL #{stuckThresholdSeconds} SECOND")
    List<Sandbox> selectStuck(@Param("stuckThresholdSeconds") long stuckThresholdSeconds);

    /**
     * 状态 RUNNING 的行，供对账（集群里还在不在）。
     *
     * @return 行列表
     */
    @Select("SELECT * FROM cue_sandbox WHERE active_flag = 1 AND state = 'RUNNING'")
    List<Sandbox> selectActiveRunning();

    /**
     * 正在停的行（RELEASING）：每一轮都收，不看 {@code expires_at}。
     *
     * <p>为什么单列一类：{@code release()} 与建 Pod 结果未知那一档（Ruling 41）都会留下 RELEASING，
     * 前者的进程可能在两条写之间崩掉，后者干脆把行交给了回收器。它们的 TTL 是 1800 秒，
     * 只靠 {@link #selectExpired()} 就等于让那个 Agent 半小时拿不到沙盒。
     *
     * @return 行列表
     */
    @Select("SELECT * FROM cue_sandbox WHERE active_flag = 1 AND state = 'RELEASING'")
    List<Sandbox> selectReleasing();

    /**
     * 非终态沙盒按状态分组计数（观测用；回收器不查这一条——它按上面四条扫描各取自己的行）。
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
