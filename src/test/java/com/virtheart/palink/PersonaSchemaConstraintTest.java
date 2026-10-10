package com.virtheart.palink;

import com.virtheart.palink.core.agent.AgentPermissions;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.agent.TaskQueue;
import com.virtheart.palink.core.model.MessageWriter;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import io.agentscope.core.message.ToolUseBlock;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * V3 的三处改动在真实 MySQL 上过一遍：{@code cue_agent} 四列不写时落成什么、
 * {@code cue_pending_confirm} 的三条索引各自覆盖哪些列、{@code openCard} 生成的那一行真的插得进这张表、
 * {@code uk_tool_call} 的幂等、
 * 状态那条前置 UPDATE（PENDING 与 deleted=0 两个条件）、{@code agentscope_sessions} 的
 * {@code version} 列与三列主键。
 *
 * <p><b>跑法</b>（手动执行；连一次性容器，跑完就删，不连 {@code .env} 指向的开发库）：
 * <pre>
 * cd CueServer
 * set -a; . ./.env; set +a
 * docker run -d --name persona-probe -p 127.0.0.1:3399:3306 \
 *   -e MYSQL_ROOT_PASSWORD="$MYSQL_ROOT_PASSWORD" -e MYSQL_DATABASE=cue \
 *   -e MYSQL_USER="$MYSQL_USER" -e MYSQL_PASSWORD="$MYSQL_PASSWORD" mysql:8.0
 * until docker exec persona-probe mysql -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" -e "SELECT 1" &gt;/dev/null 2&gt;&amp;1; do sleep 2; done
 * mvn -q -Dtest=PersonaSchemaConstraintTest -Dpalink.persona.live=true \
 *   -Dspring.datasource.url="jdbc:mysql://127.0.0.1:3399/cue?useSSL=false&amp;allowPublicKeyRetrieval=true" test
 * docker rm -f persona-probe
 * </pre>
 * 本类会物理删行（{@code cue_agent}、{@code cue_pending_confirm} 都删），所以别把它指向有真实数据的库：
 * {@code -Dpalink.test.persona-user-id} 只是给行打个标，删除按记下的 id 走、与它无关，
 * 但拿真用户的号段去跑这条命令没有任何必要。不带 {@code -Dpalink.persona.live=true} 时整类 SKIPPED。
 *
 * <p><b>它证明什么</b>（单测证明不了的）：{@code gender} 的默认值真是 'UNKNOWN' 而不是空串、
 * {@code age} 与 {@code persona} 默认落成 NULL 而 {@code likes} 落成空串、
 * {@code openCard} 交出去的那一行（{@code message_id} 以空串占位）真的插得进
 * {@code cue_pending_confirm.message_id} 那条 NOT NULL 且没有默认值的列——同一份行只要把那一列留成
 * null，MyBatis-Plus 就把它整个从 INSERT 里省掉，库里当场 {@code ERROR 1364}（桩在 mapper 上的
 * 单测永远看不见这件事），
 * {@code uk_tool_call} 第二次插真的撞唯一键、{@code cue_pending_confirm} 三条索引的列序就是那三问各要的那份、
 * {@code agentscope_sessions} 的 {@code version} 列真的存在（缺了它 AgentScope 会在启动里
 * ALTER 我们的表）、{@code toTerminal} 对已非 PENDING 的行与 {@code deleted=1} 的行都真的返回 0。
 *
 * <p><b>它不证明什么</b>：列类型（VARCHAR(8) / SMALLINT UNSIGNED）、四列的列序、
 * {@code gender}/{@code likes} 拒不拒 NULL——这些是 V3 里读得出的字面，复核时照原文对眼即可；
 * 把它们写成 INFORMATION_SCHEMA 断言只是把 DDL 抄第二遍，改一列还得同步改测试。
 *
 * <p><b>它碰什么</b>：写 {@code cue_agent}（INSERT 一行探针）和 {@code cue_pending_confirm}
 * （INSERT 若干行），两张表都是又插又删。删只按 INSERT 后记下的 id（{@code cue_agent} 走裸 JDBC 的
 * {@code getGeneratedKeys()}，{@code cue_pending_confirm} 走 mapper 回填的 id），{@code @AfterEach}
 * 物理删净；{@code cue_agent} 带 {@code @TableLogic}，走 mapper 会落成 {@code deleted=1} 的残行，所以用裸 JDBC。
 * WHERE 里只有 id，按 {@code user_id} 整段删的口径已经去掉——那个号段后续任务的门控测试也在种行。
 * 唯一碰 {@code ConfirmService} 的那条用例把 {@link MessageWriter} 打成桩，所以 Mongo 一个字都不写：
 * 这一条要问的是 MySQL 那一侧插不插得进去。
 */
@SpringBootTest(properties = {
    "palink.sandbox.poll-initial-delay-ms=86400000",
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    // Task 10 的未决授权回收器（第三条 @Scheduled）：本类种的行 expires_at 在未来，那一问扫不到它们，
    // 但上下文连的是 .env 那套库——一轮 sweep 会把开发库里过期仍 PENDING 的授权翻成 EXPIRED 并改卡片。
    // 三条 @Scheduled 一起停是 TaskPollerSchedulingTest 那条对账断言的要求，不是这里的偏好。
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.persona.live", matches = "true")
class PersonaSchemaConstraintTest {

    private static final long USER_ID = Long.parseLong(System.getProperty("palink.test.persona-user-id", "9201"));

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PendingConfirmMapper pendingMapper;

    /** 本类 INSERT 的 cue_pending_confirm 行 id；cleanUp 只按它删。 */
    private final List<Long> insertedIds = new ArrayList<>();

    /** 本类 INSERT 的 cue_agent 行 id；也只按它删，不按 {@code user_id} 整段删（这个号段别人也在种行）。 */
    private final List<Long> seededAgentIds = new ArrayList<>();

    @AfterEach
    void cleanUp() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            deleteByIds(connection, "cue_pending_confirm", insertedIds);
            deleteByIds(connection, "cue_agent", seededAgentIds);
        }
        insertedIds.clear();
        seededAgentIds.clear();
    }

    @Test
    void cue_agent四列的形状与默认值如设计所述() throws Exception {
        try (Connection conn = dataSource.getConnection();
             var rs = conn.createStatement().executeQuery(
                 "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                     + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'cue_agent'")) {
            List<String> columns = new ArrayList<>();
            while (rs.next()) {
                columns.add(rs.getString(1));
            }
            assertThat(columns).contains("gender", "age", "persona", "likes");
        }
        // 真实 INSERT 一遍才叫默认值：getColumns 的 IS_AUTOINC/DATA_TYPE 与"不写这四列会落成什么"是两件事
        long probeId;
        try (Connection conn = dataSource.getConnection();
             var ps = conn.prepareStatement("INSERT INTO cue_agent (user_id, name, avatar) VALUES (?, ?, '')",
                 Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, USER_ID);
            ps.setString(2, "schema-probe");
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).as("InnoDB 自增 id 要当场记下，cleanUp 只认它").isTrue();
                probeId = keys.getLong(1);
            }
        }
        seededAgentIds.add(probeId);
        // 按记下的 id 读回：换号段跑、或上一遍留了行，都不会让这条断言读到别人的探针
        try (Connection conn = dataSource.getConnection();
             var ps = conn.prepareStatement("SELECT gender, age, likes, ISNULL(persona) FROM cue_agent WHERE id = ?")) {
            ps.setLong(1, probeId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("gender")).isEqualTo("UNKNOWN");
                assertThat(rs.getObject("age")).isNull();
                assertThat(rs.getString("likes")).isEmpty();
                assertThat(rs.getInt(4)).isEqualTo(1);
            }
        }
    }

    @Test
    void cue_pending_confirm的三条索引各自覆盖哪些列() throws Exception {
        // 这张表存在的理由就是这三问都能按索引问；列序不一样第三问就得回表，所以名字与列一起钉
        try (Connection conn = dataSource.getConnection();
             var rs = conn.createStatement().executeQuery(
                 "SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) AS COLUMNS"
                     + " FROM INFORMATION_SCHEMA.STATISTICS"
                     + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'cue_pending_confirm'"
                     + " GROUP BY INDEX_NAME")) {
            Map<String, String> columnsByIndex = new HashMap<>();
            while (rs.next()) {
                columnsByIndex.put(rs.getString(1), rs.getString(2));
            }
            assertThat(columnsByIndex)
                .as("uk_tool_call 是唯一的那条唯一键（幂等全靠它），另一条唯一约束是主键 id")
                .containsEntry("uk_tool_call", "tool_call_id")
                .containsEntry("idx_conversation_status", "conversation_id,status")
                .containsEntry("idx_status_expires", "status,expires_at");
        }
    }

    /**
     * {@code ConfirmService.openCard} 生成的那一行真的插得进 V3 的 {@code cue_pending_confirm}：
     * 走<b>真实 mapper + 真实 openCard</b>，跑完按回填的 id 读回、再由 {@code @AfterEach} 删净。
     *
     * <p>为什么只有这一层抓得住这个 bug：{@code message_id} 是 {@code NOT NULL} 且没有默认值，
     * 而 MyBatis-Plus 把 null 字段整个从 INSERT 里省掉（yaml 的 db-config 没有 insert-strategy 覆盖），
     * 于是留 null 就是 {@code ERROR 1364} —— 每一次 ASKING 都任务失败、用户永远等不到卡片。
     * mapper 打桩的那一层永远看不见它。
     *
     * <p>为什么让 openCard 自己造那一行，而不是在测试里照抄一份列清单：抄的那份和 openCard 会在
     * 六个任务里漂移，到那时这里绿着而生产仍然是死的。行由生产代码生成，这一条才跟着它一起红。
     */
    @Test
    void openCard那一行真插得进V3并回填messageId() {
        // MessageWriter 打桩：这一条只问 MySQL 插不插得进去，不该往他的开发库里塞一条会话消息
        MessageWriter writer = mock(MessageWriter.class);
        ObjectId cardId = new ObjectId();
        when(writer.append(any(), any(), any(), any(), any(), any())).thenReturn(new Document("_id", cardId));
        AgentTask task = new AgentTask();
        task.setConversationId("507f1f77bcf86cd799439011");
        task.setAgentId(9202L);
        task.setUserId(USER_ID);
        Agent agent = new Agent();
        agent.setId(9202L);
        agent.setUserId(USER_ID);
        agent.setName("schema-probe");

        PendingConfirm row = new ConfirmService(pendingMapper, writer, mock(TaskQueue.class)).openCard(task, agent,
            new ToolUseBlock("tc-opencard-" + System.nanoTime(), AgentPermissions.PERSONA_TOOL,
                Map.of("age", 26)));
        insertedIds.add(row.getId());

        assertThat(row.getId()).as("自增 id 要当场回填：@AfterEach 只按它删，删不掉就是给下一遍留残行").isNotNull();
        PendingConfirm stored = pendingMapper.selectById(row.getId());
        // 回填真的发生过（不是"那一列一直是空串"），卡片指向的就是 append 回来的那条消息
        assertThat(stored.getMessageId()).isEqualTo(cardId.toHexString());
        assertThat(stored.getStatus()).isEqualTo("PENDING");
        assertThat(stored.getToolName()).isEqualTo(AgentPermissions.PERSONA_TOOL);
    }

    @Test
    void 同一个tool_call_id插第二条撞唯一键() {
        // 号每次跑现取：万一上一遍漏了行，也是第二条撞第一条、id 已经记下、cleanUp 照样删得掉，
        // 而不是第一条就抛、什么都没记、之后每遍都红在同一个地方
        String toolCallId = "tc-dup-" + System.nanoTime();
        PendingConfirm first = row(toolCallId);
        pendingMapper.insert(first);
        insertedIds.add(first.getId());

        assertThatThrownBy(() -> pendingMapper.insert(row(toolCallId)))
            .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void 状态UPDATE只对PENDING生效第二次返回零() {
        PendingConfirm pending = row("tc-once-" + System.nanoTime());
        pendingMapper.insert(pending);
        insertedIds.add(pending.getId());

        assertThat(pendingMapper.toTerminal(pending.getId(), "ALLOWED", LocalDateTime.now())).isEqualTo(1);
        // 用户连点两次：第二次一行都改不到，端上就该看到"已处理"而不是再执行一遍
        assertThat(pendingMapper.toTerminal(pending.getId(), "ALLOWED", LocalDateTime.now())).isZero();
    }

    /**
     * {@code deleted = 0} 那半个前置条件：这条 UPDATE 是手写 SQL，MyBatis-Plus 不会替它拼逻辑删除条件，
     * 少写这一句就能把已逻辑删除的未决行改成终态（卡片再也看不见它，但状态机动了）。
     * 置 deleted 也走裸 JDBC：走 mapper 的话 MP 自己的逻辑删除过滤会先把这条 UPDATE 挡掉，验不到谓词本身。
     */
    @Test
    void 逻辑删除过的行状态UPDATE一行都改不到() throws SQLException {
        PendingConfirm pending = row("tc-deleted-" + System.nanoTime());
        pendingMapper.insert(pending);
        insertedIds.add(pending.getId());

        try (Connection conn = dataSource.getConnection();
             var ps = conn.prepareStatement("UPDATE cue_pending_confirm SET deleted = 1 WHERE id = ?")) {
            ps.setLong(1, pending.getId());
            assertThat(ps.executeUpdate()).as("种下去的那行确实在").isEqualTo(1);
        }

        assertThat(pendingMapper.toTerminal(pending.getId(), "ALLOWED", LocalDateTime.now())).isZero();
    }

    @Test
    void agentscope_sessions有version列且主键是三列() throws Exception {
        try (Connection conn = dataSource.getConnection();
             var rs = conn.createStatement().executeQuery(
                 "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"
                     + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agentscope_sessions'")) {
            List<String> columns = new ArrayList<>();
            while (rs.next()) {
                columns.add(rs.getString(1));
            }
            assertThat(columns).contains("version");
        }
        try (Connection conn = dataSource.getConnection();
             var rs = conn.createStatement().executeQuery(
                 "SELECT COLUMN_NAME, ORDINAL_POSITION FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE"
                     + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agentscope_sessions'"
                     + " AND CONSTRAINT_NAME = 'PRIMARY' ORDER BY ORDINAL_POSITION")) {
            List<String> pk = new ArrayList<>();
            while (rs.next()) {
                pk.add(rs.getString(1));
            }
            assertThat(pk).containsExactly("session_id", "state_key", "item_index");
        }
    }

    /**
     * 按 id 精确物理删除（口径照 {@link UsageStatsConstraintTest} 的同名方法）：表名是写在代码里的字面量，
     * 值全走占位符，两张表都只删本类 INSERT 回填的 id，别人的行一条都碰不到。
     * 放在 {@code @AfterEach} 而不是测试体里：断言失败也照跑，探针行不会留给下一遍。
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

    private static PendingConfirm row(String toolCallId) {
        PendingConfirm row = new PendingConfirm();
        row.setConversationId("507f1f77bcf86cd799439011");
        row.setAgentId(9202L);
        row.setUserId(USER_ID);
        row.setToolCallId(toolCallId);
        row.setToolName("agent_update_persona");
        row.setProposed("{}");
        row.setMessageId("507f1f77bcf86cd799439012");
        row.setStatus("PENDING");
        row.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        return row;
    }
}
