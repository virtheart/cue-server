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
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "palink.sandbox.live", matches = "true")
class SandboxConstraintTest {

    @Autowired
    private SandboxMapper sandboxMapper;

    @Autowired
    private AgentTaskMapper taskMapper;

    private static long agentId() {
        return Long.parseLong(System.getProperty("palink.test.agent-id", "9001"));
    }

    @AfterEach
    void cleanUp() {
        long other = agentId() + 1;
        sandboxMapper.delete(Wrappers.<Sandbox>lambdaQuery()
            .in(Sandbox::getAgentId, List.of(agentId(), other)));
        taskMapper.delete(Wrappers.<AgentTask>lambdaQuery().eq(AgentTask::getAgentId, agentId()));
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
            .isInstanceOf(DuplicateKeyException.class);
        // 再证明 deleted 也参与生成列：逻辑删除第一条之后，第二条就该插得进
        sandboxMapper.deleteById(first.getId());

        Sandbox third = sandboxRow(SandboxStates.RESERVED);
        sandboxMapper.insert(third);

        assertThat(third.getId()).isNotNull();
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

    @Test
    void 领取查询会跳过正忙的那个Agent() {
        taskMapper.insert(queuedTask(1L));
        taskMapper.insert(queuedTask(2L));
        AgentTask first = taskMapper.selectOne(Wrappers.<AgentTask>lambdaQuery()
            .eq(AgentTask::getAgentId, agentId()).eq(AgentTask::getSeq, 1L));
        AgentTask second = taskMapper.selectOne(Wrappers.<AgentTask>lambdaQuery()
            .eq(AgentTask::getAgentId, agentId()).eq(AgentTask::getSeq, 2L));
        taskMapper.markRunning(first.getId());

        Long claimable = taskMapper.selectClaimableId();

        // 这个 Agent 的第二条不该被领走；领到别的 Agent 的行也算通过，但绝不能是 second 这条
        assertThat(claimable).isNotEqualTo(second.getId());
    }

    private AgentTask queuedTask(long seq) {
        AgentTask task = new AgentTask();
        task.setAgentId(agentId());
        task.setUserId(1L);
        task.setConversationId("665f0c000000000000000000");
        task.setTriggerType("USER");
        task.setStatus("QUEUED");
        task.setSeq(seq);
        task.setError("");
        return task;
    }
}
