package com.virtheart.palink.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.virtheart.palink.entity.PendingConfirm;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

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
     * 按框架那次调用的 id 问一句"这张卡是不是已经开过"，<b>且只问这个人名下的那一行</b>。
     *
     * <p>{@code AND user_id = #{userId}} 是<b>契约的一半，不是可选的收窄</b>：{@code tool_call_id}
     * 由模型供应商发号而不是本系统生成，同一个模型在不同会话里复用同一个 id 完全可能。不带归属去问，
     * 用户 B 那一轮挂起的块就会命中用户 A 的行：B 既拿不到新账本行也拿不到卡片（回合停在"仍等表态"），
     * 而他后来点的那张卡在 {@code ConfirmService#decide} 里 404——查得到的那条装着 A 的参数。
     * 本仓的口径一直是"归属是服务层做隔离用的内部条件，任何一条读写都要带着它"，
     * 同表的另外两条读（{@code ConfirmService#decide}、{@code AgentReplyService#resume}）都带着。
     *
     * <p>带上它之后，撞号的收场从"静默借别人那一行"换成响亮的那一种：这一问问不出来 ⇒
     * {@code ConfirmService#openCard} 按本轮归属<b>新开一行</b>，而 {@code uk_tool_call}
     * 是<b>全局</b>裸唯一键（V3:30），那一次 insert 在真库上撞键、任务落 FAILED。
     * 要把"跨租户撞号也开得出卡"改成可能的形状，得先动那条唯一键的语义（V3 已冻结，不归本层）。
     *
     * <p>为什么不写成 {@code selectOne(lambdaQuery().eq(getToolCallId, …))}：这一问与
     * {@code AgentReplyService#resume} 那一问（按 id + userId 读账本）在单测层共用同一个
     * {@code selectOne(any())} 桩，Mockito 看不出 wrapper 里的条件（MyBatis-Plus 延迟绑定，
     * Task 5 / Task 8 撞的是同一面墙），于是"按什么键问"这件事一条断言都钉不住。
     * 分开一个方法名之后，测试能钉住<b>递出去的就是这次调用的 id 加本轮的归属人</b>
     * （换任一个参数就红，见 {@code ConfirmCardTest}）；至于这两个参数落进 SQL 之后走的是不是
     * {@code tool_call_id} 与 {@code user_id} 那两列，仍然是真库那道账（Task 11）。
     *
     * <p>{@code deleted = 0} 必须自己写：裸 {@code @Select} 绕过了 MyBatis-Plus 的逻辑删除注入
     * （与 {@link #toTerminal} 同一个道理）。本仓从不对这张表 deleteById（{@code uk_tool_call}
     * 是裸唯一键，标删后再插同一个 tool_call_id 会直接撞键），作废一律走 status。
     *
     * @param toolCallId 框架的 {@code ToolUseBlock.id}，即 {@code uk_tool_call} 那一列
     * @param userId     本轮任务的归属人；只有他名下的行才答得出来
     * @return 已经为<b>这个人</b>的这次调用落过账的那一行；没落过时返回 {@code null}
     *         （含"id 确实存在、但在别人账上"那种撞号）
     */
    @Select("SELECT * FROM cue_pending_confirm WHERE tool_call_id = #{toolCallId} AND user_id = #{userId} "
        + "AND deleted = 0 LIMIT 1")
    PendingConfirm selectByToolCallId(@Param("toolCallId") String toolCallId, @Param("userId") Long userId);

    /**
     * 过期仍未决的行，供回收器扫；走 {@code idx_status_expires}（V3:32）。
     *
     * <p><b>阈值是传进来的参数，不是 SQL 里的 {@code NOW(3)}</b>（派发补充 §1）。这一列的写入方是 Java：
     * {@code ConfirmService#openCard} 用 {@code LocalDateTime.now().plusMinutes(TTL)} 落
     * {@code expires_at}，{@link #toTerminal} 的 {@code update_time} 同样是 Java 侧的时刻 ——
     * 比较值跟着换成本地时钟就是<b>两个时钟比大小</b>。本仓确实把两边统一过
     * （{@code TimeZoneInitializer} 把 JVM 默认时区设成 {@code palink.time-zone}，
     * Hikari 的 {@code connection-init-sql} 又把会话 {@code time_zone} 设成同一个值，
     * 那两件事由 {@code SandboxConstraintTest#会话时区与Java默认时区一致且NOW与Java墙上时间对齐} 钉着），
     * 但那份一致是<b>两套配置碰巧指向同一个键</b>的结果：连接池换成不带 init-sql 的那条路、
     * 或谁把 {@code palink.time-zone} 改成别的值而容器时区没跟着动，
     * {@code NOW(3)} 就会整体偏移几小时，每一行都"提前过期"或"永不过期"，
     * 而 mock 掉 mapper 的套件全绿（时钟不在它的观察面上）。写和读同源，这一条就不有这个失效面。
     *
     * <p>{@code deleted = 0} 必须自己写：裸 {@code @Select} 绕过 MyBatis-Plus 的逻辑删除注入
     * （与 {@link #toTerminal}、{@link #selectByToolCallId} 同一道理）。
     *
     * <p>真库上"按真实 {@code DATETIME(3)} 存进去再取出来，过期判定仍成立"这一条<b>目前没证</b>，
     * 归 Task 11 的门控用例（种一行 {@code expires_at = now-1min} 与一行 {@code now+1min}，
     * 断言只有前者被选中）：那才是把时区整体偏移也能测出来的写法，而它需要真的 MySQL。
     *
     * @param now 比较用的此刻，Java 侧时钟
     * @return 过期且仍未决的行
     */
    @Select("SELECT * FROM cue_pending_confirm WHERE status = 'PENDING' AND deleted = 0 "
        + "AND expires_at < #{now}")
    List<PendingConfirm> selectExpiredPending(@Param("now") LocalDateTime now);
}
