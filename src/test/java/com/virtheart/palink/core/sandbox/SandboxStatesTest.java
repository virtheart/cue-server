package com.virtheart.palink.core.sandbox;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 状态集合与 DDL 里生成列的判定必须一致：ACTIVE 少一个状态，那个状态的行就不占额度；
 * ACTIVE 多一个终态，沙盒就再也建不回来。两处靠这段测试对齐，别靠记忆。
 *
 * <p>前两条只钉 Java 这一侧（改 DDL 时一声不吭），后两条去读真实的 DDL：抠出生成列
 * {@code IN (...)} 里那串状态，与 {@link SandboxStates#activeStates()} 整串比相等。
 * 只有这样，"一处规则而不是两处"才是事实而不是注释里的愿望。
 *
 * <p>读的是<b>两份</b>，不是一份：{@code sql/cue_sandbox.sql} 是表定义的原件，
 * {@code sql/migration/2026_10_08_sandbox_tables.sql} 是运维真正执行的那份（三表原样拼接，
 * 由 plan 规定不许改成引用）。只守前一份的话，改后一份——比如把 {@code 'RELEASING'} 删掉——
 * 测试照绿而线上那条 {@code uk_agent_active} 管的行已经和 Java 说的不是同一批；
 * 漂移只会发生在两份之间，所以两份都得对齐。
 *
 * <p>这套正则只看得见 {@code IN (...)} 里的状态名，看不见生成列的另一半
 * {@code AND deleted = 0}（把它整段删掉，抠出来的集合一字不差）；
 * deleted 那一半由门控的 {@code SandboxConstraintTest#逻辑删除的行不再占额度} 在真库上钉。
 */
class SandboxStatesTest {

    /** 生成列判定里的 IN 清单；捕获组只要括号内那一段。 */
    private static final Pattern IN_LIST = Pattern.compile("IN\\s*\\(([^)]*)\\)");

    /** 表定义原件（Task 8 Step 1 的产物）。 */
    private static final String DDL = "/sql/cue_sandbox.sql";

    /** 运维实际执行的迁移（同一句 CREATE TABLE 原样拼在第三段里）。 */
    private static final String MIGRATION = "/sql/migration/2026_10_08_sandbox_tables.sql";

    @Test
    void 非终态四个终态三个() {
        assertThat(SandboxStates.activeStates())
            .isEqualTo(Set.of("RESERVED", "STARTING", "RUNNING", "RELEASING"));
    }

    @Test
    void 终态判定与集合互斥() {
        for (String active : SandboxStates.activeStates()) {
            assertThat(SandboxStates.isTerminal(active)).as(active).isFalse();
        }
        assertThat(SandboxStates.isTerminal("RELEASED")).isTrue();
        assertThat(SandboxStates.isTerminal("FAILED")).isTrue();
        assertThat(SandboxStates.isTerminal("LOST")).isTrue();
    }

    @Test
    void 建表脚本里的非终态清单与Java集合一字不差() throws IOException {
        assertThat(activeFlagStatesFrom(DDL))
            .as("cue_sandbox.sql 里 active_flag 的生成列判定与 SandboxStates.ACTIVE 必须是同一串状态；"
                + "两边不同步时 uk_agent_active 管的行与 isActive 说的行就不是同一批，1:1 就散了")
            .isEqualTo(SandboxStates.activeStates());
    }

    @Test
    void 迁移脚本里的非终态清单也与Java集合一字不差() throws IOException {
        assertThat(activeFlagStatesFrom(MIGRATION))
            .as("迁移脚本是运维真正执行的那份：它单独被改（少一态、多一终态）时，"
                + "正式库上的 uk_agent_active 会与 SandboxStates 判的不是同一批行，而这份守卫必须当场红")
            .isEqualTo(SandboxStates.activeStates());
    }

    /**
     * 从 classpath 上的某份 DDL 里取出 active_flag 生成列 IN (...) 中的状态名。
     *
     * <p>读 classpath 不读源码路径：surefire 跑之前会 process-resources，拿到的一定是本次构建的那份；
     * 按 {@code src/main/resources/...} 去读则依赖工作目录，换个人跑就红在"文件找不到"上。
     * 资源不在、行数不是 1、没有 IN 清单，三种情况都在这里当场失败——静默跳过等于这条约束没人守。
     *
     * @param resource classpath 上的 DDL 位置（表定义原件或迁移脚本）
     * @return 生成列判定里的那组状态名
     * @throws IOException 读不到资源流时
     */
    private static Set<String> activeFlagStatesFrom(String resource) throws IOException {
        String ddl;
        try (InputStream in = SandboxStatesTest.class.getResourceAsStream(resource)) {
            assertThat(in).as(resource + " 没在 classpath 上").isNotNull();
            ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<String> columns = ddl.lines()
            .filter(line -> line.strip().startsWith("`active_flag`"))
            .toList();
        assertThat(columns).as(resource + " 里 active_flag 生成列应当只有一行").hasSize(1);
        Matcher matcher = IN_LIST.matcher(columns.get(0));
        assertThat(matcher.find()).as(resource + " 的 active_flag 判定里要有 state IN (...) 这一串").isTrue();
        return Arrays.stream(matcher.group(1).split(","))
            .map(state -> state.strip().replace("'", ""))
            .collect(Collectors.toSet());
    }
}
