package com.virtheart.palink;

import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.ModelCallLog;
import com.virtheart.palink.entity.vo.UsageAgentVO;
import com.virtheart.palink.entity.vo.UsageTokensVO;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.mapper.ModelCallLogMapper;
import com.virtheart.palink.service.UsageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * token 用量聚合的两条 SQL 在真实 MySQL 上过一遍：范围边界、空列口径、按 Agent 分组与名字/头像映射、用户隔离。
 *
 * <p><b>跑法</b>（手动执行；连的就是 {@code .env} 指向那套库）：
 * <pre>
 * cd CueServer
 * set -a; . ./.env; set +a
 * mvn -q -Dtest=UsageStatsConstraintTest -Dpalink.usage.live=true test
 * </pre>
 * 不带 {@code -Dpalink.usage.live=true} 时整类跳过（{@link EnabledIfSystemProperty}）：
 * 裸 {@code mvn test} 里它是 SKIPPED，一行业务数据都不碰。
 *
 * <p><b>它证明什么</b>（单测证明不了的）：{@code create_time} 的 DATETIME 比较到底含不含边界那一刻、
 * {@code COALESCE(SUM(...), 0)} 对 NULL 行是"贡献 0 但仍计数"还是整套漏掉、LEFT JOIN 不中时
 * 名字/头像两列回什么、{@code ORDER BY total DESC} 在并列上的行为——这些只有真库答得了。
 *
 * <p><b>它碰什么</b>：只写自己种的 {@code cue_model_call_log} 行（专用 {@code user_id}，默认 9001，
 * {@code -Dpalink.test.usage-user-id} 可换）与两行 {@code cue_agent}（INSERT 让库分配 id，
 * 不占任何具体号段）。{@code @AfterEach} 按记录下来的 id 精确删净——cue_agent 带
 * {@code @TableLogic}，MP 的删除会落成 {@code deleted=1} 的残行，所以这里走裸 JDBC 物理删。
 * 别人的行一个 WHERE 条件都碰不到：两条 DELETE 都按本类 INSERT 回填的 id 收口。
 *
 * <p>轮询与回收器照 {@link SandboxConstraintTest} 的口径停摆（见类上三条属性）：
 * 本类连的是 {@code .env} 那个库，活调度器会去领真实用户的任务、删真实用户的 Pod，
 * 而这件事在本类输出里看不见。
 */
@SpringBootTest(properties = {
    // 门控测试要的是"这两条 SQL 的行为"，不是"整条链路跑起来"；轮询器留在这里会领走真实用户的任务
    "palink.sandbox.poll-initial-delay-ms=86400000",
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    // Task 10 的未决授权回收器（第三条 @Scheduled）：一轮 sweep 会把 .env 库里过期仍 PENDING 的授权
    // 翻成 EXPIRED 并去改那张卡，这里同样推迟
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.usage.live", matches = "true")
class UsageStatsConstraintTest {

    /** 专用用户：落在 9001 段位（与 SandboxConstraintTest 的合成 id 同一习惯），-D 可换。 */
    private static final long USER_ID = Long.parseLong(System.getProperty("palink.test.usage-user-id", "9001"));

    /** 只用来验隔离的另一个用户：本类只给他种一行，断言"他的账里也只有他自己的"。 */
    private static final long OTHER_USER_ID = USER_ID + 1;

    /** cue_agent 里绝不会有的 agent id：验"行缺失"的兜底（名字 —、头像空）。 */
    private static final long MISSING_AGENT_ID = 9_000_000_001L;

    /** 甲的头像对象 key：展不展开、展成什么，由 {@link AvatarView} 说了算，这里只钉"用的是同一条规则"。 */
    private static final String AVATAR_KEY = "users/" + USER_ID + "/usage-stats/avatar.png";

    @Autowired
    private UsageService usageService;

    @Autowired
    private AvatarView avatarView;

    @Autowired
    private AgentMapper agentMapper;

    @Autowired
    private ModelCallLogMapper modelCallLogMapper;

    @Autowired
    private DataSource dataSource;

    /** 本类 INSERT 出来的行 id，cleanUp 只按它删。 */
    private final List<Long> seededLogIds = new ArrayList<>();

    private final List<Long> seededAgentIds = new ArrayList<>();

    private long agentA;
    private long agentB;

    @AfterEach
    void cleanUp() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            deleteByIds(connection, "cue_model_call_log", seededLogIds);
            deleteByIds(connection, "cue_agent", seededAgentIds);
        }
        seededLogIds.clear();
        seededAgentIds.clear();
    }

    /**
     * 三个范围各自"边界那一刻进、边界前一秒不进"，顺带把两档空列口径钉死：
     * 全空的行贡献 0 但仍算一次调用（calls 里数得到），total 为空而 input/output 有值的行
     * 只按 input/output 计入、total 恒等于 {@code SUM(total_tokens)} 不重算。
     */
    @Test
    void 三个范围的边界在真库上一进一出() {
        seedAll();

        UsageTokensVO today = usageService.tokens(USER_ID, "today");
        assertThat(today.getTotal()).as("今天：只有恰在今天零点那条（昨天 23:59:59 的不算）").isEqualTo(15);
        assertThat(today.getInput()).isEqualTo(10);
        assertThat(today.getOutput()).isEqualTo(5);
        assertThat(today.getCached()).isEqualTo(2);
        assertThat(today.getCalls()).isEqualTo(1);

        UsageTokensVO week = usageService.tokens(USER_ID, "7d");
        assertThat(week.getTotal())
            .as("近 7 天：6 天前零点那条要进（150），7 天前 23:59:59 那条不许进（2）；total 空的行不重算")
            .isEqualTo(565);
        assertThat(week.getInput()).as("含 total 空而 input=7 的那条；全空那条贡献 0").isEqualTo(417);
        assertThat(week.getOutput()).isEqualTo(158);
        assertThat(week.getCached()).as("cached 只有报了数的行参与（空列不加，也不回填）").isEqualTo(22);
        assertThat(week.getCalls()).as("全空那条也算一次调用（COUNT(*) 不看列）").isEqualTo(5);

        UsageTokensVO all = usageService.tokens(USER_ID, "all");
        assertThat(all.getTotal()).as("全部：7d 之外那条补进来（+2），total 仍是 SUM(total_tokens)").isEqualTo(567);
        assertThat(all.getInput()).isEqualTo(418);
        assertThat(all.getOutput()).isEqualTo(159);
        assertThat(all.getCached()).isEqualTo(23);
        assertThat(all.getCalls()).isEqualTo(6);
    }

    /**
     * 分 Agent 榜：出现过日志的 agent_id 一个不许少（含 cue_agent 里缺行的）、total 降序、
     * 名字与头像要么来自 cue_agent（头像必须展成 URL）要么是缺行兜底。
     */
    @Test
    void 按Agent分组排序与名字头像映射都在真库上对上() {
        seedAll();

        List<UsageAgentVO> agents = usageService.tokens(USER_ID, "all").getAgents();
        assertThat(agents).extracting(UsageAgentVO::getAgentId)
            .as("降序：乙 400 > 甲 167 > 缺行 0；缺行那条也必须出现")
            .containsExactly(agentB, agentA, MISSING_AGENT_ID);

        UsageAgentVO b = agents.get(0);
        assertThat(b.getName()).isEqualTo("用量乙");
        assertThat(b.getAvatar()).as("库里头像列为空串的 Agent 展成空").isNull();
        assertThat(b.getTotal()).isEqualTo(400);
        assertThat(b.getCalls()).isEqualTo(1);

        UsageAgentVO a = agents.get(1);
        assertThat(a.getName()).isEqualTo("用量甲");
        assertThat(a.getAvatar())
            .as("头像必须走与 ConversationVO 同一条展开规则（库里的 key 原样丢出去就是漏了一条规则）")
            .isEqualTo(avatarView.url(AVATAR_KEY))
            .endsWith(AVATAR_KEY);
        assertThat(a.getTotal()).isEqualTo(167);
        assertThat(a.getInput()).isEqualTo(118);
        assertThat(a.getOutput()).isEqualTo(59);
        assertThat(a.getCalls()).isEqualTo(4);

        UsageAgentVO missing = agents.get(2);
        assertThat(missing.getName()).as("cue_agent 里查无此行时用 —").isEqualTo("—");
        assertThat(missing.getAvatar()).isNull();
        assertThat(missing.getTotal()).isZero();
        assertThat(missing.getInput()).isZero();
        assertThat(missing.getOutput()).isZero();
        assertThat(missing.getCalls()).as("空列的行是实打实的一次调用").isEqualTo(1);
    }

    /** 用户隔离：别人的行一条都不进我的总量、我的拆分；反向也一样——他那份只看得到自己的。 */
    @Test
    void 别人的行一条都不进我的账() {
        seedAll();

        UsageTokensVO mine = usageService.tokens(USER_ID, "all");
        assertThat(mine.getTotal()).as("别人那条 19998 混进来就不是 567 了").isEqualTo(567);
        assertThat(mine.getCalls()).isEqualTo(6);
        assertThat(mine.getAgents()).extracting(UsageAgentVO::getAgentId)
            .as("别人行指向的 agent 也不许借他的行加到我的组上")
            .containsExactly(agentB, agentA, MISSING_AGENT_ID);

        UsageTokensVO theirs = usageService.tokens(OTHER_USER_ID, "all");
        assertThat(theirs.getTotal()).as("反向：隔离不是把两边都查空——他自己的账照样看得到").isEqualTo(19998);
        assertThat(theirs.getInput()).isEqualTo(9999);
        assertThat(theirs.getOutput()).isEqualTo(9999);
        assertThat(theirs.getCached()).isEqualTo(9999);
        assertThat(theirs.getCalls()).isEqualTo(1);
        assertThat(theirs.getAgents()).extracting(UsageAgentVO::getAgentId)
            .as("他的拆分里也只有他自己那一条")
            .containsExactly(agentA);
    }

    /**
     * 造数：甲（有头像 key）承担边界与空列的全部花样，乙（头像空串）只是把降序压出区分度，
     * 缺行用一个够不到的合成 id，另给别的用户一条大额行验隔离。
     *
     * <p>边界行都用整秒：DATETIME(3) 对多余的小数位有舍入行为，23:59:59 与 00:00:00 两张牌
     * 不必再靠毫秒微秒去挤。
     */
    private void seedAll() {
        LocalDate today = LocalDate.now();
        agentA = seedAgent("用量甲", AVATAR_KEY);
        agentB = seedAgent("用量乙", "");

        seedLog(USER_ID, agentA, today.minusDays(6).atStartOfDay(), 100, 50, 20, 150);
        seedLog(USER_ID, agentA, today.minusDays(6).atStartOfDay().minusSeconds(1), 1, 1, 1, 2);
        seedLog(USER_ID, MISSING_AGENT_ID, today.minusDays(1).atTime(12, 0), null, null, null, null);
        seedLog(USER_ID, agentA, today.atStartOfDay().minusSeconds(1), 7, 3, null, null);
        seedLog(USER_ID, agentB, today.minusDays(2).atTime(10, 0), 300, 100, 0, 400);
        seedLog(USER_ID, agentA, today.atStartOfDay(), 10, 5, 2, 15);
        seedLog(OTHER_USER_ID, agentA, today.minusDays(1).atTime(9, 0), 9999, 9999, 9999, 19998);
    }

    private long seedAgent(String name, String avatar) {
        Agent agent = new Agent();
        agent.setUserId(USER_ID);
        agent.setName(name);
        agent.setAvatar(avatar);
        agent.setStatus("CREATED");
        agentMapper.insert(agent);
        seededAgentIds.add(agent.getId());
        return agent.getId();
    }

    private void seedLog(long userId, long agentId, LocalDateTime createTime,
                         Integer input, Integer output, Integer cached, Integer total) {
        ModelCallLog row = new ModelCallLog();
        row.setUserId(userId);
        row.setAgentId(agentId);
        row.setScene("AGENT_RUN");
        row.setAttemptNo(1);
        row.setModelConfigId(1L);
        row.setProvider("usage-stats-test");
        row.setModelCode("usage-stats-test");
        row.setStatus("SUCCESS");
        row.setStartTime(createTime);
        row.setCreateTime(createTime);
        row.setInputTokens(input);
        row.setOutputTokens(output);
        row.setCachedTokens(cached);
        row.setTotalTokens(total);
        modelCallLogMapper.insert(row);
        seededLogIds.add(row.getId());
    }

    /**
     * 按 id 精确物理删除。表名是剥在代码里的字面量，值全部走占位符；
     * 两个表都只删本类 INSERT 回填的 id，不可能碰到别人已有的行。
     */
    private static void deleteByIds(Connection connection, String table, List<Long> ids) throws SQLException {
        if (ids.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        try (PreparedStatement statement =
                 connection.prepareStatement("DELETE FROM " + table + " WHERE id IN (" + placeholders + ")")) {
            for (int i = 0; i < ids.size(); i++) {
                statement.setLong(i + 1, ids.get(i));
            }
            statement.executeUpdate();
        }
    }
}
