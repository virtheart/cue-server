package com.virtheart.palink;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
 * <p>每条测试自己清自己的行（agent_id 用 -D 传进来的专用值），并且<b>不靠事务回滚</b>——
 * 唯一键的行为要看真实数据，回滚会让第二次插入根本看不见第一次。
 *
 * <p>这里的领取轮询与兜底回收器都是刻意停掉的（见类上那两条 {@code poll-initial-delay-ms=86400000} 与
 * {@code reaper-interval-ms=3600000}）：
 * 本类种的 QUEUED 行与真轮询器读的是<b>同一条</b>领取查询，不停掉就是它先抢走、
 * 把行改成 RUNNING 再因为"智能体不存在"落成 FAILED —— 断言会红，而 {@code @AfterEach} 撤不回这段状态改动。
 * 回收器那条同理，而且它读的是本类种的 {@code cue_sandbox} 非终态行：一轮 sweep 会在两条断言之间把它们
 * terminalize 掉，顺带去删 .env 那个集群里的 Pod。
 */
@SpringBootTest(properties = {
    // 门控测试要的是"这一条 SQL/这一个类库的行为"，不是"整条链路跑起来"；
    // 轮询器留在这里只会抢走自己种的行，所以把首轮推迟到测试早就跑完之后
    "palink.sandbox.poll-initial-delay-ms=86400000",
    // 回收器（Task 14）同理，而且这里更直接：本种的行就是 cue_sandbox 里非终态的那几条，
    // 一轮 sweep 会在断言之间把它们 terminalize 掉（并去删 .env 那个集群里的 Pod）
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.sandbox.live", matches = "true")
class SandboxConstraintTest {

    @Autowired
    private SandboxMapper sandboxMapper;

    @Autowired
    private AgentTaskMapper taskMapper;

    private static long agentId() {
        return Long.parseLong(System.getProperty("palink.test.agent-id", "9001"));
    }

    /** 领取测试里"别的 Agent"用的 id：与 {@link #agentId()} 及其 +1 都不撞。 */
    private static long freeAgent() {
        return agentId() + 2;
    }

    @AfterEach
    void cleanUp() {
        // +1 是"集群求和"那条造的终态沙盒，+2 是"领取查询"那条造的别的 Agent 的两条任务；
        // 沙盒与任务都按这三个 id 清，漏一个就会把下一轮跑的造数前提弄脏
        List<Long> agents = List.of(agentId(), agentId() + 1, freeAgent());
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
