package com.virtheart.palink.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * token 用量的聚合查询面：总量一行 + 按 Agent 分组一页，都只读 {@code cue_model_call_log}。
 *
 * <p>起点 {@code from} 用 {@code <if>} 进 SQL：{@code all} 传 null，那时候<b>条件整段都不出现</b>，
 * 不是拿一个哨兵时刻（如 1970）去比——后者是把"没有过滤"翻译成"过滤到某个早得没人用过的时刻"，
 * 一旦哪天真出现更早的账就悄悄丢行。时间列是 {@code create_time}（日志落库时刻），
 * 不是 {@code start_time}：契约按前者过滤。
 *
 * <p>三个口径写死在这里，服务层不再算第二遍：
 * <ul>
 *   <li><b>空列算 0</b>：{@code COALESCE(SUM(col), 0)}——{@code SUM} 本来就忽略 NULL 行
 *       （那几行对合计贡献 0），兜的是"范围内一行都没有"时 {@code SUM} 回 NULL；</li>
 *   <li><b>total 不重算</b>：{@code COALESCE(SUM(total_tokens), 0)} 就是供应商报的原值。
 *       行里 {@code total_tokens} 为空而 input/output 有值时（调用点只在拿到 usage 时写这三列，
 *       供应商偶尔不回 total），拿 input+output 补出来的数会与"供应商报的账"对不上，那是另一种失真；</li>
 *   <li><b>calls 就是 COUNT(*)</b>：一次尝试一行，失败与空 token 的行都算一次调用。</li>
 * </ul>
 *
 * <p>分 Agent 那条<b>不排 deleted</b> 也不会漏行：{@code cue_model_call_log} 没有逻辑删除列
 * （账和凭证只归档不删），LEFT JOIN {@code cue_agent} 只按 id 对——历史账对应的 Agent 行哪怕已被
 * 逻辑删除，物理行还在，名字与头像照样取得到；契约里"行缺失"指的是这个 id 在表里查无此 row
 * （如老数据指向了已被物理清理的实例），那才由服务层兜成 {@code —} 与空头像。
 * {@code agent_id IS NULL} 的行（标题生成等非 Agent 链路）只进总量，不进分 Agent 榜——
 * 契约里每个元素都带数字 {@code agentId}，且端上没有"无 Agent"这一档可渲染。
 *
 * <p>排序 {@code total DESC} 并列时再按 {@code agent_id} 升序：契约只要求降序，
 * 补第二键是为了同样的数据每次返回同一顺序（端上列表与门控测试都少一份随机）。
 */
@Mapper
public interface UsageMapper {

    /**
     * 当前用户、指定起点之后的 token 合计。
     *
     * @param userId 归属用户（调用方保证是当前登录的那个）
     * @param from   起点（含），{@code all} 传 null 表示不加时间条件
     * @return 合计行；范围内没有行时各列都是 0（COALESCE 兜住，别让 null 变成 NPE），calls 为 0
     */
    @Select("<script>"
        + "SELECT COALESCE(SUM(total_tokens), 0) AS total, COALESCE(SUM(input_tokens), 0) AS input, "
        + "COALESCE(SUM(output_tokens), 0) AS output, COALESCE(SUM(cached_tokens), 0) AS cached, "
        + "COUNT(*) AS calls "
        + "FROM cue_model_call_log WHERE user_id = #{userId} "
        + "<if test='from != null'>AND create_time &gt;= #{from}</if>"
        + "</script>")
    TotalsRow sumTotals(@Param("userId") Long userId, @Param("from") LocalDateTime from);

    /**
     * 当前用户、指定起点之后的按 Agent 合计，total 降序。
     *
     * <p>名字与头像由 LEFT JOIN 带出，头像列存的是对象 key，展开成 URL 是服务层的事
     * （复用 {@code AvatarView}，不在这里拼）。
     *
     * @param userId 归属用户
     * @param from   起点（含），{@code all} 传 null 表示不加时间条件
     * @return 每个出现过日志的 agent_id 一行（含 cue_agent 里查无此行的），无数据时空列表
     */
    @Select("<script>"
        + "SELECT l.agent_id AS agent_id, a.name AS name, a.avatar AS avatar, "
        + "COALESCE(SUM(l.total_tokens), 0) AS total, COALESCE(SUM(l.input_tokens), 0) AS input, "
        + "COALESCE(SUM(l.output_tokens), 0) AS output, COUNT(*) AS calls "
        + "FROM cue_model_call_log l LEFT JOIN cue_agent a ON a.id = l.agent_id "
        + "WHERE l.user_id = #{userId} AND l.agent_id IS NOT NULL "
        + "<if test='from != null'>AND l.create_time &gt;= #{from} </if>"
        + "GROUP BY l.agent_id, a.name, a.avatar "
        + "ORDER BY total DESC, agent_id ASC"
        + "</script>")
    List<AgentRow> sumByAgent(@Param("userId") Long userId, @Param("from") LocalDateTime from);

    /**
     * @param total  total_tokens 合计
     * @param input  input_tokens 合计
     * @param output output_tokens 合计
     * @param cached cached_tokens 合计（input 的子集，不参与相加）
     * @param calls  行数
     */
    record TotalsRow(Long total, Long input, Long output, Long cached, Long calls) {
    }

    /**
     * @param agentId 日志里的 agent_id（cue_agent 里可能没有这一行）
     * @param name    名称，JOIN 不中时为 null（由服务层兜成 —）
     * @param avatar  头像列原值（对象 key 或空串），JOIN 不中时为 null
     * @param total   total_tokens 合计
     * @param input   input_tokens 合计
     * @param output  output_tokens 合计
     * @param calls   行数
     */
    record AgentRow(Long agentId, String name, String avatar, Long total, Long input, Long output, Long calls) {
    }
}
