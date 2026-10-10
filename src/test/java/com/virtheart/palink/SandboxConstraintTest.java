package com.virtheart.palink;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.k8s.K8sClusterReader;
import com.virtheart.palink.core.sandbox.SandboxGateway;
import com.virtheart.palink.core.sandbox.SandboxProperties;
import com.virtheart.palink.core.sandbox.SandboxReaper;
import com.virtheart.palink.core.sandbox.SandboxStates;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentTaskMapper;
import com.virtheart.palink.mapper.SandboxMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.TimeZone;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 1:1 配额与同 Agent 串行必须在真实 MySQL 上验：它们的落点是生成列上的唯一键，
 * H2 和内存 mock 都造不出"生成列"这件事。
 *
 * <p>跑法（他执行；库用临时实例，别连正式库）：
 * <pre>
 * mvn -q -Dtest=SandboxConstraintTest -Dpalink.sandbox.live=true \
 *     -Dspring.datasource.url="jdbc:mysql://127.0.0.1:3399/cue?useSSL=false&allowPublicKeyRetrieval=true" \
 *     -Dspring.datasource.username=root -Dspring.datasource.password=$PW \
 *     -Dpalink.test.agent-id=9001 test
 * </pre>
 *
 * <p>库是临时实例时还要多带一把合成钥匙 {@code -Dpalink.sandbox.master-key=<44 字符 base64>}：
 * 上下文里的 {@code CredentialCipher} 缺主密钥就拒绝启动（刻意的 fail-fast），而一次性库里写不出
 * 任何以后要解开的凭据，所以这把钥匙在这里是无害的。正式库上绝不这么跑
 * （同 {@link K8sClusterRegisterTest} 的告诫：命令行的钥匙压过 .env，会把真实行加密成再也解不开的密文）。
 *
 * <p><b>临时库的时区不再需要额外照顾</b>：连接池每条连接都会执行
 * {@code SET time_zone = '${palink.time-zone}'}（{@code spring.datasource.hikari.connection-init-sql}），
 * 所以容器化的 MySQL 默认跑 UTC 也没关系——两个来源（SQL 的 {@code NOW(3)} 与 Java 的
 * {@code LocalDateTime}）现在同口径，这一条由本类的 {@code 会话时区与Java默认时区一致…} 断言钉住。
 *
 * <p>每条测试自己清自己的行（agent_id 用 -D 传进来的专用值），并且<b>不靠事务回滚</b>——
 * 唯一键的行为要看真实数据，回滚会让第二次插入根本看不见第一次。
 *
 * <p>这里的领取轮询与兜底回收器都是刻意停掉的（见类上那两条 {@code poll-initial-delay-ms=86400000} 与
 * {@code reaper-interval-ms=3600000}）：
 * 本类种的 QUEUED 行与真轮询器读的是<b>同一条</b>领取查询，不停掉就是它先抢走、
 * 把行改成 RUNNING 再因为"智能体不存在"落成 FAILED —— 断言会红，而 {@code @AfterEach} 撤不回这段状态改动。
 * 回收器那条同理，而且它读的是本类种的 {@code cue_sandbox} 非终态行：一轮 sweep 会在两条断言之间把它们
 * terminalize 掉，顺带去删 .env 那个集群里的 Pod。
 *
 * <p>Ruling 52 之后，<b>Reaper 的四条扫描 SQL</b>（含 {@code selectStuck(阈值)} 的
 * {@code INTERVAL #{...} SECOND} 参数化、以及回收器"删前重读"那道守卫）也在这里对真库过一遍：
 * 它们只有 mock 读过，而 mock 答不了"这段 SQL 在 MySQL 上到底选谁"。这些断言看的都是本类自己种的行。
 */
@SpringBootTest(properties = {
    // 门控测试要的是"这一条 SQL/这一个类库的行为"，不是"整条链路跑起来"；
    // 轮询器留在这里只会抢走自己种的行，所以把首轮推迟到测试早就跑完之后
    "palink.sandbox.poll-initial-delay-ms=86400000",
    // 回收器（Task 14）同理，而且这里更直接：本种的行就是 cue_sandbox 里非终态的那几条，
    // 一轮 sweep 会在断言之间把它们 terminalize 掉（并去删 .env 那个集群里的 Pod）
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    // Task 10 的未决授权回收器（第三条 @Scheduled）：一轮 sweep 会把库里过期仍 PENDING 的授权翻成
    // EXPIRED 并去改那张卡，那种写动作用 @AfterEach 撤不回来
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.sandbox.live", matches = "true")
class SandboxConstraintTest {

    @Autowired
    private SandboxMapper sandboxMapper;

    @Autowired
    private AgentTaskMapper taskMapper;

    @Autowired
    private SandboxProperties properties;

    @Autowired
    private DataSource dataSource;

    private static long agentId() {
        return Long.parseLong(System.getProperty("palink.test.agent-id", "9001"));
    }

    /** 领取测试里"别的 Agent"用的 id：与 {@link #agentId()} 及其 +1 都不撞。 */
    private static long freeAgent() {
        return agentId() + 2;
    }

    @AfterEach
    void cleanUp() {
        // 沙盒行的 Agent 从 agentId() 一直占到 +7（四条扫描与逻辑删除那几条各用一个 Agent）。
        // 任务还只按 +0/+1/+2 清：沙盒与任务都按这一整段清，漏一个就会把下一轮跑的造数前提弄脏
        List<Long> agents = LongStream.rangeClosed(0, 7).map(offset -> agentId() + offset).boxed().toList();
        sandboxMapper.delete(Wrappers.<Sandbox>lambdaQuery().in(Sandbox::getAgentId, agents));
        taskMapper.delete(Wrappers.<AgentTask>lambdaQuery().in(AgentTask::getAgentId, agents));
    }

    private Sandbox sandboxRow(String state) {
        Sandbox sandbox = new Sandbox();
        sandbox.setAgentId(agentId());
        sandbox.setUserId(1L);
        sandbox.setConnCode("constraint-check");
        sandbox.setNamespace("palink-sandbox");
        sandbox.setPodName("sbx-" + System.nanoTime());
        sandbox.setPodUid("");
        sandbox.setProfile("DEV");
        sandbox.setImage("palink-sandbox-dev:local");
        sandbox.setCpuMillis(1000);
        sandbox.setMemoryMb(1024);
        sandbox.setState(state);
        sandbox.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        sandbox.setStopReason("");
        return sandbox;
    }

    @Test
    void 同一个Agent的第二条非终态沙盒插不进去() {
        sandboxMapper.insert(sandboxRow(SandboxStates.RESERVED));

        assertThatThrownBy(() -> sandboxMapper.insert(sandboxRow(SandboxStates.RUNNING)))
            .isInstanceOf(DuplicateKeyException.class)
            .hasMessageContaining("uk_agent_active");
    }

    @Test
    void 进终态之后可以再建一条() {
        sandboxMapper.insert(sandboxRow(SandboxStates.RUNNING));
        Sandbox first = sandboxMapper.selectActiveByAgent(agentId());
        sandboxMapper.markTerminal(first.getId(), SandboxStates.RELEASED, "任务结束");

        Sandbox second = sandboxRow(SandboxStates.RESERVED);
        sandboxMapper.insert(second);

        assertThat(sandboxMapper.selectActiveByAgent(agentId()).getId()).isEqualTo(second.getId());
    }

    @Test
    void 逻辑删除的行不再占额度() {
        sandboxMapper.insert(sandboxRow(SandboxStates.RUNNING));
        Sandbox first = sandboxMapper.selectActiveByAgent(agentId());
        // 先证明"占着"：第二条非终态插不进去
        assertThatThrownBy(() -> sandboxMapper.insert(sandboxRow(SandboxStates.RUNNING)))
            .isInstanceOf(DuplicateKeyException.class)
            .hasMessageContaining("uk_agent_active");
        // 再证明 deleted 也参与生成列：逻辑删除第一条之后，第二条就该插得进
        sandboxMapper.deleteById(first.getId());

        Sandbox third = sandboxRow(SandboxStates.RESERVED);
        sandboxMapper.insert(third);

        // 与"进终态之后可以再建一条"同一口径：回读确认占着额度的就是这条新行
        // （只断言 third.getId() 非 null 等于让 MyBatis 的回填替数据库作证，插被拒也照样非 null）
        assertThat(sandboxMapper.selectActiveByAgent(agentId()).getId()).isEqualTo(third.getId());
    }

    @Test
    void 集群求和只算非终态行() {
        // 非终态那条：本 Agent 的 RUNNING
        sandboxMapper.insert(sandboxRow(SandboxStates.RUNNING));
        // 终态那条：换个 Agent 造，同集群。直接以 RELEASED 落库就行——生成列只负责推导，不限制初始值
        Sandbox dead = sandboxRow(SandboxStates.RELEASED);
        dead.setAgentId(agentId() + 1);
        sandboxMapper.insert(dead);

        SandboxMapper.UsageRow used = sandboxMapper.sumActiveUsage("constraint-check");

        assertThat(used.cpuMillis()).isEqualTo(1000L);       // 只有非终态那条算进来
        assertThat(used.memoryMb()).isEqualTo(1024L);
    }

    /**
     * 剩下三条语句也在真库上过一遍：{@code renewExpiresAt} / {@code transition} /
     * {@code countActiveByState} 是 Task 13/14 唯一会写的三条，而它们的前提只有真实 MySQL 答得了——
     * 生成列能不能出现在 UPDATE 的 WHERE 里、终态行还续不续得动、非终态分组里会不会混进终态。
     *
     * <p>这条不在 brief 的六条里，加它的原因不是"多一条好看"：Mapper 的签名与 SQL 到 Task 16 才第一次
     * 被端到端跑到，太晚了；这里一次跑完，七条方法里就没有一条是"没执行过的字符串"。
     */
    @Test
    void 续期状态迁移与分组计数只认非终态行() {
        sandboxMapper.insert(sandboxRow(SandboxStates.RUNNING));
        Sandbox active = sandboxMapper.selectActiveByAgent(agentId());
        LocalDateTime pushed = LocalDateTime.now().plusHours(2);

        assertThat(sandboxMapper.renewExpiresAt(active.getId(), pushed)).isEqualTo(1);
        // 回读确认写进去的是新时刻（DATETIME(3) 只保留到毫秒，留一分钟余量够判向，也不依赖两边时区一致）
        assertThat(sandboxMapper.selectById(active.getId()).getExpiresAt()).isAfter(pushed.minusMinutes(1));

        List<SandboxMapper.StateCount> grouped = sandboxMapper.countActiveByState();
        assertThat(grouped).extracting(SandboxMapper.StateCount::state).contains(SandboxStates.RUNNING);
        assertThat(grouped).extracting(SandboxMapper.StateCount::cnt).allSatisfy(cnt ->
            assertThat(cnt).as("分组计数不可能是 0 或负").isGreaterThanOrEqualTo(1L));

        // 前置状态不对就改不动——并发迁移只有先到的一方成功（这条 SQL 的语义只有真库能验）
        assertThat(sandboxMapper.transition(active.getId(), SandboxStates.RESERVED,
            SandboxStates.RELEASING, "")).as("当前是 RUNNING，前置 RESERVED 不成立").isZero();
        assertThat(sandboxMapper.transition(active.getId(), SandboxStates.RUNNING,
            SandboxStates.RELEASING, "准备停")).isEqualTo(1);
        assertThat(sandboxMapper.transition(active.getId(), SandboxStates.RUNNING,
            SandboxStates.RELEASING, "")).as("已经不在 RUNNING 上了").isZero();
        // RELEASING 仍占额度，所以 markTerminal 改得动，并把 released_at 打上
        assertThat(sandboxMapper.markTerminal(active.getId(), SandboxStates.RELEASED, "任务结束")).isEqualTo(1);
        assertThat(sandboxMapper.selectById(active.getId()).getReleasedAt()).as("进终态要打上时刻").isNotNull();

        assertThat(sandboxMapper.renewExpiresAt(active.getId(), pushed)).as("终态行不该被续期").isZero();
        assertThat(sandboxMapper.countActiveByState())
            .extracting(SandboxMapper.StateCount::state)
            .as("非终态分组里不许出现终态")
            .doesNotContain(SandboxStates.RELEASED, SandboxStates.FAILED, SandboxStates.LOST);
    }

    @Test
    void 同一个Agent的第二条RUNNING任务同样撞唯一键() {
        taskMapper.insert(queuedTask(1L));
        taskMapper.insert(queuedTask(2L));
        AgentTask first = taskMapper.selectOne(Wrappers.<AgentTask>lambdaQuery()
            .eq(AgentTask::getAgentId, agentId()).eq(AgentTask::getSeq, 1L));
        AgentTask second = taskMapper.selectOne(Wrappers.<AgentTask>lambdaQuery()
            .eq(AgentTask::getAgentId, agentId()).eq(AgentTask::getSeq, 2L));

        taskMapper.markRunning(first.getId());

        assertThatThrownBy(() -> taskMapper.markRunning(second.getId()))
            .isInstanceOf(DuplicateKeyException.class)
            .hasMessageContaining("uk_agent_running");
    }

    /**
     * 领取查询的真实语义，不是"没领到那条坏的就算过"。
     *
     * <p>brief 给的写法 {@code assertThat(claimable).isNotEqualTo(second.getId())} 在真库上是<b>空过的</b>：
     * 那个库里只有这一个 Agent 的两条任务，第一条转 RUNNING 之后派生表就是空集，{@code claimable} 为
     * {@code null}，"不等于 second 的 id" 自动成立——把领取 SQL 改成永远返回空，这一条照样绿。
     * （评审按原造数手跑同一条 SQL 得到的是 0 行；本轮把窗口改成 {@code LIMIT 0} 跑同一条测试，
     * 旧写法绿、新写法红在 {@code expected: …L but was: null}，两者同向。）
     *
     * <p>现在补上另一个 Agent 的两条：seq 1 已收尾（{@code SUCCEEDED}，故意比排队那条小）、seq 3 在排队。
     * 断言领到的正是排队那条，一次钉住三件事：正忙 Agent 的后来者没被领走（少了 {@code NOT EXISTS} 反连接
     * 它会以 seq 2 抢到队首）、别的 Agent 照旧被服务（永远返回空的写法在这里必红）、
     * 收尾过的不许重领（少了 {@code x.status = 'QUEUED'} 就会领到 seq 1 那条）。
     *
     * <p>这条只回答"选出的是哪一行"，不回答"领的时候加了哪几把锁"：这里单会话、跑在 autocommit 里，
     * {@code SKIP LOCKED} 与派生表窗口的锁面收益根本不会显现（那是 Task 7 用两个并发会话实测过的，
     * 见 {@code AgentTaskMapper} 的类注释）。把派生表整层拆掉写成单级查询，语义不变，这条照绿——别指望它守着窗口。
     */
    @Test
    void 领取查询会跳过正忙的那个Agent() {
        taskMapper.insert(queuedTask(1L));
        taskMapper.insert(queuedTask(2L));
        taskMapper.insert(task(freeAgent(), 1L, "SUCCEEDED"));
        AgentTask waiting = task(freeAgent(), 3L, "QUEUED");
        taskMapper.insert(waiting);
        AgentTask first = taskMapper.selectOne(Wrappers.<AgentTask>lambdaQuery()
            .eq(AgentTask::getAgentId, agentId()).eq(AgentTask::getSeq, 1L));
        AgentTask second = taskMapper.selectOne(Wrappers.<AgentTask>lambdaQuery()
            .eq(AgentTask::getAgentId, agentId()).eq(AgentTask::getSeq, 2L));
        taskMapper.markRunning(first.getId());

        Long claimable = taskMapper.selectClaimableId();

        assertThat(claimable)
            .as("正忙 Agent 的第二条（id=%s）不该被领走，别的 Agent 排队那条（id=%s）必须领得到，"
                + "已收尾的那条更不许被重领", second.getId(), waiting.getId())
            .isEqualTo(waiting.getId());
    }

    /**
     * 四条扫描各选到该选的行（Ruling 52）：过期、正在停、对账、卡住各一条，
     * 逐条断言"选到且只选到该选的那行"。mock 版（SandboxReaperTest）给的是桩，这里给的是 SQL 本人的答案。
     *
     * <p>对账那一类故意是"两条都选"：{@code selectActiveRunning} 的谓词就是 {@code state='RUNNING'}，
     * 而一条 RUNNING 行过期之后照样 RUNNING——两类天然重叠，回收器靠"对账排在过期前"与
     * {@code markTerminal} 的 0 行 no-op（先收掉的那一方留住 stop_reason）解重叠，不靠扫描互斥。
     */
    @Test
    void 四条扫描各选到该选的行() {
        Sandbox expired = sandboxRow(SandboxStates.RUNNING);
        expired.setExpiresAt(LocalDateTime.now().minusMinutes(10));
        sandboxMapper.insert(expired);

        Sandbox releasing = sandboxRow(SandboxStates.RELEASING);
        releasing.setAgentId(agentId() + 1);
        sandboxMapper.insert(releasing);

        Sandbox running = sandboxRow(SandboxStates.RUNNING);
        running.setAgentId(agentId() + 2);
        sandboxMapper.insert(running);

        Sandbox stuck = sandboxRow(SandboxStates.RESERVED);
        stuck.setAgentId(agentId() + 3);
        stuck.setCreateTime(LocalDateTime.now().minusMinutes(5));
        sandboxMapper.insert(stuck);

        assertThat(sandboxMapper.selectExpired()).extracting(Sandbox::getId)
            .as("过期那一类：expires_at 已过的行").containsExactly(expired.getId());
        assertThat(sandboxMapper.selectReleasing()).extracting(Sandbox::getId)
            .as("正在停那一类：RELEASING 不看 expires_at").containsExactly(releasing.getId());
        assertThat(sandboxMapper.selectActiveRunning()).extracting(Sandbox::getId)
            .as("对账那一类把 RUNNING 都交出去（过期的那条也在，重叠由扫描顺序解）")
            .containsExactlyInAnyOrder(expired.getId(), running.getId());
        assertThat(sandboxMapper.selectStuck(280)).extracting(Sandbox::getId)
            .as("卡住那一类：create_time 早于阈值的 RESERVED（280 是生产默认 2×(120+20)）")
            .containsExactly(stuck.getId());
    }

    /**
     * {@code selectStuck} 的 {@code INTERVAL #{stuckThresholdSeconds} SECOND} 必须真的从参数来（Ruling 52）：
     * 同一行、两个阈值给出不同结果，写死成字面量就过不了这条。
     * 参数名写错时这里也只会看到 {@code BindingException}——这条 SQL 到今天为止唯一的读者就是这里。
     */
    @Test
    void 卡死阈值的参数真的生效() {
        Sandbox stuck = sandboxRow(SandboxStates.RESERVED);
        // 200 秒前占位：比 140 大、比 280 小，正好卡在两个阈值中间
        stuck.setCreateTime(LocalDateTime.now().minusSeconds(200));
        sandboxMapper.insert(stuck);

        assertThat(sandboxMapper.selectStuck(140)).extracting(Sandbox::getId)
            .as("140 秒阈值要选到它").containsExactly(stuck.getId());
        assertThat(sandboxMapper.selectStuck(280)).extracting(Sandbox::getId)
            .as("同一批行放到 280 秒阈值下就选不到——阈值必须真的进 SQL，不是字面量")
            .isEmpty();

        // 把 create_time 调早 5 分钟（生产默认阈值 2×(120+20)=280 下算卡死）
        sandboxMapper.update(null, Wrappers.<Sandbox>lambdaUpdate()
            .eq(Sandbox::getId, stuck.getId())
            .set(Sandbox::getCreateTime, LocalDateTime.now().minusMinutes(5)));
        assertThat(sandboxMapper.selectStuck(280)).extracting(Sandbox::getId)
            .as("5 分钟前占位的行在默认阈值下必须被选到").containsExactly(stuck.getId());

        // 刚占位的行在任何阈值下都不许算卡死（"140 秒选不到"的那一侧）
        Sandbox fresh = sandboxRow(SandboxStates.RESERVED);
        fresh.setAgentId(agentId() + 1);
        fresh.setCreateTime(LocalDateTime.now());
        sandboxMapper.insert(fresh);

        assertThat(sandboxMapper.selectStuck(140)).extracting(Sandbox::getId)
            .as("刚占位的行还在合法建立窗口里").containsExactly(stuck.getId());
        assertThat(sandboxMapper.selectStuck(280)).extracting(Sandbox::getId)
            .as("同上，默认阈值也不该碰它").containsExactly(stuck.getId());
    }

    /**
     * 回收器的"删前重读"（Ruling 57）在真库上的那一角：扫描的旧快照与行"当下的样子"不一致时，
     * 本轮既不删 Pod 也不写终态。
     *
     * <p>mock 版（SandboxReaperTest）已经钉过这个分支；这里要真库的是它给不了的两件：
     * DATETIME(3) 回读之后 {@code Objects.equals} 的判据、以及 {@code renewExpiresAt} 真的把行改了之后
     * 那次 {@code selectById} 读到新值。两侧都造——被顺延的行必须原封不动、没人动过的行必须照常收口：
     * 少了后者，"整轮什么都不做"的实现也会让这条测试绿。
     *
     * <p>回收器用假网关/假集群读在本地拼：真 bean 会把整表四类全扫一遍、并按 .env 那个库里的集群行去删真实 Pod。
     * {@code settle} 是私有方法，反射进去——扫描出的旧快照只有这么喂得进去
     * （sweep 内部的扫描与收口之间没有缝，那份不一致只可能来自真并发）。
     */
    @Test
    void 扫描后被顺延的行回收器不删也不写终态() {
        Sandbox renewed = sandboxRow(SandboxStates.RUNNING);
        renewed.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        sandboxMapper.insert(renewed);
        // 扫描那一刻的快照：expires_at 已过
        Sandbox staleSnapshot = sandboxMapper.selectById(renewed.getId());

        // 快照与收口之间，另一条线程的 acquire 把它顺延到将来
        assertThat(sandboxMapper.renewExpiresAt(renewed.getId(), LocalDateTime.now().plusMinutes(30))).isEqualTo(1);

        SandboxGateway gateway = mock(SandboxGateway.class);
        K8sClusterReader clusters = mock(K8sClusterReader.class);
        when(clusters.require(any())).thenThrow(new IllegalStateException("临时库没有集群行"));
        SandboxReaper reaper = new SandboxReaper(sandboxMapper, gateway, clusters, properties);

        // 先跑一整轮扫描：顺延过的行连"过期"那一类都进不去
        reaper.sweep();
        assertThat(sandboxMapper.selectById(renewed.getId()).getState())
            .as("顺延过的行不许被任何一类收走").isEqualTo(SandboxStates.RUNNING);

        // 再把旧快照喂给收口：重读看见不一致，本轮整个不碰它（连删都不删）
        settle(reaper, staleSnapshot, SandboxStates.LOST, "超时未回收（expires_at 已过）");

        Sandbox after = sandboxMapper.selectById(renewed.getId());
        assertThat(after.getState()).isEqualTo(SandboxStates.RUNNING);
        assertThat(after.getReleasedAt()).as("没被写终态就不该有 released_at").isNull();
        assertThat(after.getStopReason()).as("stop_reason 一个字都不许动").isEmpty();
        assertThat(sandboxMapper.selectActiveByAgent(renewed.getAgentId())).as("额度还在它手里").isNotNull();

        // 对照组：没人动过的同款行，同一个 settle 必须把它收成 LOST——否则"跳过"可能是"整条路没跑"
        Sandbox doomed = sandboxRow(SandboxStates.RUNNING);
        doomed.setAgentId(agentId() + 1);
        doomed.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        sandboxMapper.insert(doomed);
        settle(reaper, sandboxMapper.selectById(doomed.getId()), SandboxStates.LOST, "超时未回收（expires_at 已过）");

        Sandbox collected = sandboxMapper.selectById(doomed.getId());
        assertThat(collected.getState()).isEqualTo(SandboxStates.LOST);
        assertThat(collected.getReleasedAt()).isNotNull();
        assertThat(collected.getStopReason()).contains("超时未回收");

        // 临时库里没有集群行：整条路一次删除都不该发生（对照组的收口走的是"读不到集群"那一支）
        verify(gateway, never()).deletePod(any(), any());
    }

    /**
     * 逻辑删除的行哪一类扫描都看不见（Ruling 52 的尾巴）：四条扫描走的都是生成列
     * {@code active_flag = 1}，而删除会让它归 NULL。
     *
     * <p>先证明"这些行真的在表里、扫描看得见"（删除前各选到一次），再删，再插四条同形状的活行：
     * 删除侧必须一条都不剩，活行侧必须每条都在——两边合起来，"看不见"才不是"查询坏了"的另一种说法。
     */
    @Test
    void 逻辑删除的行哪一类扫描都看不见() {
        Sandbox deletedExpired = sandboxRow(SandboxStates.RUNNING);
        deletedExpired.setExpiresAt(LocalDateTime.now().minusMinutes(10));
        Sandbox deletedReleasing = sandboxRow(SandboxStates.RELEASING);
        deletedReleasing.setAgentId(agentId() + 1);
        Sandbox deletedRunning = sandboxRow(SandboxStates.RUNNING);
        deletedRunning.setAgentId(agentId() + 2);
        Sandbox deletedStuck = sandboxRow(SandboxStates.RESERVED);
        deletedStuck.setAgentId(agentId() + 3);
        deletedStuck.setCreateTime(LocalDateTime.now().minusMinutes(5));
        List<Sandbox> deleted = List.of(deletedExpired, deletedReleasing, deletedRunning, deletedStuck);
        deleted.forEach(sandboxMapper::insert);

        // 删除前：四类各自看得见它们（表里有行、谓词匹配）
        assertThat(sandboxMapper.selectExpired()).extracting(Sandbox::getId).contains(deletedExpired.getId());
        assertThat(sandboxMapper.selectReleasing()).extracting(Sandbox::getId).contains(deletedReleasing.getId());
        assertThat(sandboxMapper.selectActiveRunning()).extracting(Sandbox::getId)
            .contains(deletedExpired.getId(), deletedRunning.getId());
        assertThat(sandboxMapper.selectStuck(280)).extracting(Sandbox::getId).contains(deletedStuck.getId());

        deleted.forEach(row -> sandboxMapper.deleteById(row.getId()));

        // 删除后：换成四条同形状的活行，四类必须"只选到活的那条"
        Sandbox liveExpired = sandboxRow(SandboxStates.RUNNING);
        liveExpired.setAgentId(agentId() + 4);
        liveExpired.setExpiresAt(LocalDateTime.now().minusMinutes(10));
        Sandbox liveReleasing = sandboxRow(SandboxStates.RELEASING);
        liveReleasing.setAgentId(agentId() + 5);
        Sandbox liveRunning = sandboxRow(SandboxStates.RUNNING);
        liveRunning.setAgentId(agentId() + 6);
        Sandbox liveStuck = sandboxRow(SandboxStates.RESERVED);
        liveStuck.setAgentId(agentId() + 7);
        liveStuck.setCreateTime(LocalDateTime.now().minusMinutes(5));
        List.of(liveExpired, liveReleasing, liveRunning, liveStuck).forEach(sandboxMapper::insert);

        assertThat(sandboxMapper.selectExpired()).extracting(Sandbox::getId)
            .as("过期扫描：活行在、已删的四条一条都不在").containsExactly(liveExpired.getId());
        assertThat(sandboxMapper.selectReleasing()).extracting(Sandbox::getId)
            .as("正在停扫描：同上").containsExactly(liveReleasing.getId());
        assertThat(sandboxMapper.selectActiveRunning()).extracting(Sandbox::getId)
            .as("对账扫描：同上（两条 RUNNING 的活行都在）")
            .containsExactlyInAnyOrder(liveExpired.getId(), liveRunning.getId());
        assertThat(sandboxMapper.selectStuck(280)).extracting(Sandbox::getId)
            .as("卡死扫描：同上").containsExactly(liveStuck.getId());
    }

    /**
     * 两个来源同口径：会话时区 == JVM 默认时区，且 SQL 的 {@code NOW(3)} 与 Java 的 {@code now()}
     * 只差秒级。统一之前这里差 8 小时（{@code NOW(3)} 是容器 UTC，Java 是 +08），
     * 沙盒 TTL 因此实际是"配置值 + 8 小时"——这条断言就是那个 bug 的哨兵。
     *
     * <p>用生产那套 DataSource 拿连接：{@code connection-init-sql} 是连接池行为，另起一个 JDBC 面就验不到它。
     */
    @Test
    void 会话时区与Java默认时区一致且NOW与Java墙上时间对齐() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT @@session.time_zone AS tz, NOW(3) AS db_now")) {
            assertThat(rs.next()).isTrue();

            assertThat(rs.getString("tz"))
                .as("连接池的 connection-init-sql 必须把会话时区设成配置那个区")
                .isEqualTo(TimeZone.getDefault().getID());

            LocalDateTime dbNow = rs.getObject("db_now", LocalDateTime.class);
            assertThat(Duration.between(dbNow, LocalDateTime.now()).abs())
                .as("SQL 的 NOW(3) 与 Java 的 now() 必须是同一个墙上时间口径")
                .isLessThan(Duration.ofSeconds(2));
        }
    }

    /**
     * 走一遍回收器的私有 {@code settle}：扫描快照只有这个口子喂得进去（见上一条测试的说明）。
     */
    private static void settle(SandboxReaper reaper, Sandbox snapshot, String to, String reason) {
        try {
            Method method = SandboxReaper.class.getDeclaredMethod("settle", Sandbox.class, String.class, String.class);
            method.setAccessible(true);
            method.invoke(reaper, snapshot, to, reason);
        }
        catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("SandboxReaper.settle 的签名变了，这条在库断言要跟着改", ex);
        }
    }

    private AgentTask queuedTask(long seq) {
        return task(agentId(), seq, "QUEUED");
    }

    private AgentTask task(long agentId, long seq, String status) {
        AgentTask task = new AgentTask();
        task.setAgentId(agentId);
        task.setUserId(1L);
        task.setConversationId("665f0c000000000000000000");
        task.setTriggerType("USER");
        task.setStatus(status);
        task.setSeq(seq);
        task.setError("");
        return task;
    }
}
