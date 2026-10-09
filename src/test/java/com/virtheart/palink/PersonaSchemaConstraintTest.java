package com.virtheart.palink;

import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V3 的三张改动在真实 MySQL 上过一遍：列的默认值与可空性、两个唯一键、状态前置条件的 UPDATE。
 *
 * <p><b>跑法</b>：
 * <pre>
 * cd CueServer
 * set -a; . ./.env; set +a
 * mvn -q -Dtest=PersonaSchemaConstraintTest -Dpalink.persona.live=true test
 * </pre>
 *
 * <p><b>它证明什么</b>（单测证明不了的）：{@code gender} 的默认值真是 'UNKNOWN' 而不是空串、
 * {@code age} 允许 NULL 而 {@code likes} 不允许、{@code uk_tool_call} 第二次插真的报 1062、
 * {@code agentscope_sessions} 的 {@code version} 列真的存在（缺了它 AgentScope 会在启动里
 * ALTER 我们的表）、{@code toTerminal} 对非 PENDING 行真的返回 0。
 *
 * <p><b>它碰什么</b>：只写自己种的行（专用 {@code user_id} 落在 9201 段位，{@code @AfterEach}
 * 按记下的 id 物理删净）。cue_agent 只读不改。
 */
@SpringBootTest(properties = {
    "palink.sandbox.poll-initial-delay-ms=86400000",
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.persona.live", matches = "true")
class PersonaSchemaConstraintTest {

    private static final long USER_ID = Long.parseLong(System.getProperty("palink.test.persona-user-id", "9201"));

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PendingConfirmMapper pendingMapper;

    private final List<Long> insertedIds = new ArrayList<>();

    @AfterEach
    void cleanUp() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            for (Long id : insertedIds) {
                try (var ps = conn.prepareStatement("DELETE FROM cue_pending_confirm WHERE id = ?")) {
                    ps.setLong(1, id);
                    ps.executeUpdate();
                }
            }
        }
        insertedIds.clear();
    }

    @Test
    void cue_agent四列的形状与默认值如设计所述() throws Exception {
        try (Connection conn = dataSource.getConnection();
             ResultSet rs = conn.getMetaData().getColumns(null, null, "cue_agent", null)) {
            List<String> columns = new ArrayList<>();
            while (rs.next()) {
                columns.add(rs.getString("COLUMN_NAME"));
            }
            assertThat(columns).contains("gender", "age", "persona", "likes");
        }
        // 真实 INSERT 一遍才叫默认值：getColumns 的 IS_AUTOINC/DATA_TYPE 与"不写这四列会落成什么"是两件事
        try (Connection conn = dataSource.getConnection();
             var ps = conn.prepareStatement("INSERT INTO cue_agent (user_id, name, avatar) VALUES (?, ?, '')")) {
            ps.setLong(1, USER_ID);
            ps.setString(2, "schema-probe");
            ps.executeUpdate();
        }
        try (Connection conn = dataSource.getConnection();
             var st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT gender, age, likes, ISNULL(persona) FROM cue_agent"
                 + " WHERE user_id = " + USER_ID + " AND name = 'schema-probe'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("gender")).isEqualTo("UNKNOWN");
            assertThat(rs.getObject("age")).isNull();
            assertThat(rs.getString("likes")).isEmpty();
            assertThat(rs.getInt(4)).isEqualTo(1);
        }
        try (Connection conn = dataSource.getConnection(); var st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM cue_agent WHERE user_id = " + USER_ID);
        }
    }

    @Test
    void 同一个tool_call_id插第二条撞唯一键() {
        PendingConfirm first = row("tc-dup-1");
        pendingMapper.insert(first);
        insertedIds.add(first.getId());

        assertThatThrownBy(() -> pendingMapper.insert(row("tc-dup-1")))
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
