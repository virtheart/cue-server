package com.virtheart.palink.core.sandbox;

import com.virtheart.palink.core.k8s.ClusterExhaustedException;
import com.virtheart.palink.core.k8s.ClusterPool;
import com.virtheart.palink.core.k8s.NodeCapacityReader.Allocatable;
import com.virtheart.palink.core.sandbox.SandboxGateway.SandboxFileEntry;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.SandboxMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * acquire 的分支就是 spec §3.3 那几段话，逐条钉：
 * 复用已有非终态沙盒（并顺延 expires_at）、没有则选集群插 RESERVED、建 Pod 在锁外、
 * 等就绪转 RUNNING、任何一步失败转 FAILED（额度自然消失）、
 * 建 Pod 超时【不】换集群重试（否则一次超时会留下两个集群各一个容器）。
 *
 * <p>"不复用别人的行"这条也在：acquire 只按本 agentId 查，userId 用于跨用户拒绝。
 * 沙盒是 Agent 独占资源，串到别人那去等于把两个 Agent 的记忆接在同一个文件系统上。
 *
 * <p>另外三条是这一层最贵的事实，各自有专门的测试，不靠注释维持：
 * <ol>
 *   <li><b>任何不是"交出一个 RUNNING 沙盒"的退出，都不许在 cue_sandbox 里留下非终态行</b>
 *       （{@link #acquire的每一条非RUNNING退出都不留下非终态行()}）。那一行就是 {@code uk_agent_active}
 *       的额度本体，留下它等于把这个 Agent 永久卡死。</li>
 *   <li><b>状态迁移一律走带前置条件的 {@code transition(...)}</b>，返回 0 就是"被并发改走了"，
 *       必须当场发现、当场不接管（{@link #转RUNNING时被回收器抢走就不交出这个沙盒()}）。</li>
 *   <li><b>exec 的两档失败分开处置</b>：4xx 是指令级，原样抛回、不判沙盒死亡；
 *       5xx/连接级是沙箱级，也原样抛回，但"这个 Pod 真没了"由对账判定，不在这里顺手重建。</li>
 * </ol>
 *
 * <p>桩的形状有一处必须说明：{@code transition}/{@code markTerminal}/{@code renewExpiresAt} 都是
 * 返回影响行数的守卫式更新，而 Mockito 对没桩过的 int 方法返回 0——实现会把 0 读成"被并发改走"。
 * 所以 {@link Harness} 把"没人抢"这件事显式桩成 1，要演并发抢先的测试再各自覆写回 0。
 */
class SandboxLifecycleTest {

    private SandboxMapper mapper;

    private ClusterPool clusterPool;

    private FakeGateway gateway;

    private ImageManifestChecker checker;

    private SandboxProperties properties;

    private SandboxLifecycle lifecycle;

    /** 跨协作方的有序轨迹：网关调用与账本迁移都往这里写一条，"RELEASING 在删 Pod 之前"才有着力点。 */
    private List<String> trace;

    /** 这一轮的假协作方；"落库当时的 RESERVED 快照"挂在它身上（见 {@link Harness#insertedStates}）。 */
    private Harness harness;

    /** 网关假实现：记录调用，不碰集群。 */
    private static final class FakeGateway implements SandboxGateway {

        final List<String> calls = new ArrayList<>();

        private final List<String> trace;

        RuntimeException failCreate;

        RuntimeException failReady;

        RuntimeException failExec;

        RuntimeException failDelete;

        /** {@code NoClassDefFoundError} 那一档：Error 不是 RuntimeException，字段得分开。 */
        Error failCreateError;

        /** waitReady 实际拿到的秒数——STARTING 预算的唯一可见证据。 */
        Long readyTimeoutSeconds;

        Long execTimeoutSeconds;

        FakeGateway(List<String> trace) {
            this.trace = trace;
        }

        private void record(String call) {
            calls.add(call);
            trace.add(call);
        }

        @Override
        public SandboxHandle createPod(K8sCluster cluster, Sandbox sandbox) {
            record("create");
            if (failCreateError != null) {
                throw failCreateError;
            }
            if (failCreate != null) {
                throw failCreate;
            }
            return new SandboxHandle(sandbox.getNamespace(), sandbox.getPodName(), "uid-new");
        }

        @Override
        public void waitReady(K8sCluster cluster, SandboxHandle handle, long timeoutSeconds) {
            record("ready");
            readyTimeoutSeconds = timeoutSeconds;
            if (failReady != null) {
                throw failReady;
            }
        }

        @Override
        public void deletePod(K8sCluster cluster, SandboxHandle handle) {
            record("delete");
            if (failDelete != null) {
                throw failDelete;
            }
        }

        @Override
        public boolean podGone(K8sCluster cluster, SandboxHandle handle) {
            record("gone");
            return true;
        }

        @Override
        public String tailLogs(K8sCluster cluster, SandboxHandle handle, int lines) {
            return "agent not listening";
        }

        @Override
        public ExecResult exec(K8sCluster cluster, SandboxHandle handle, String command, long timeoutSeconds) {
            record("exec:" + command);
            execTimeoutSeconds = timeoutSeconds;
            if (failExec != null) {
                throw failExec;
            }
            return new ExecResult(0, "42", "", false);
        }

        @Override
        public FileContent readFile(K8sCluster cluster, SandboxHandle handle, String path) {
            record("read:" + path);
            if (failExec != null) {
                throw failExec;
            }
            return new FileContent("x", true);
        }

        @Override
        public void writeFile(K8sCluster cluster, SandboxHandle handle, String path, String content) {
            record("write:" + path);
            if (failExec != null) {
                throw failExec;
            }
        }

        @Override
        public FileListing listFiles(K8sCluster cluster, SandboxHandle handle, String path) {
            record("list:" + path);
            if (failExec != null) {
                throw failExec;
            }
            return new FileListing(List.of(new SandboxFileEntry("a.py", false, 1L)), true);
        }
    }

    /** 一套干净的假协作方：setUp 用一份，"每条退出"那条要一轮一份，计数才互不污染。 */
    private static final class Harness {

        private final SandboxMapper mapper = mock(SandboxMapper.class);

        private final ClusterPool clusterPool = mock(ClusterPool.class);

        private final ImageManifestChecker checker = mock(ImageManifestChecker.class);

        private final List<String> trace = new ArrayList<>();

        private final FakeGateway gateway = new FakeGateway(trace);

        private final SandboxProperties properties = new SandboxProperties();

        /**
         * RESERVED 落库那一刻的 state / pod_uid / expires_at。
         *
         * <p>这三列必须在插进去的当时取：实现之后会把<em>同一个对象</em>继续改成 STARTING/RUNNING、
         * 填上 pod_uid、再顺延 expires_at，{@code ArgumentCaptor} 事后读到的都是改完之后的样子
         * ——那正是"RESERVED 先落库"这条分支唯一需要证明的东西，不能靠事后读。
         */
        private final List<String> insertedStates = new ArrayList<>();

        private final List<String> insertedPodUids = new ArrayList<>();

        private final List<LocalDateTime> insertedExpiresAt = new ArrayList<>();

        private final SandboxLifecycle lifecycle;

        private Harness() {
            when(checker.check(anyString())).thenReturn(new ImageManifestChecker.Result(true, "OK"));
            when(clusterPool.pick(any(SandboxProfile.class)))
                .thenReturn(new ClusterPool.Picked(cluster(), new Allocatable(4000, 4096)));
            when(mapper.insert(any(Sandbox.class))).thenAnswer(invocation -> {
                Sandbox row = invocation.getArgument(0, Sandbox.class);
                insertedStates.add(row.getState());
                insertedPodUids.add(row.getPodUid());
                insertedExpiresAt.add(row.getExpiresAt());
                trace.add("insert:" + row.getState());
                row.setId(9L);
                return 1;
            });
            // 正常路径（"没人抢"）的桩。transition/markTerminal/renewExpiresAt 都是返回影响行数的
            // 守卫式更新，而 Mockito 对没桩过的 int 方法返回 0 —— 实现会把 0 读成"被并发改走"，
            // 于是每条正常路径都变成异常路径。要演并发抢先的测试在自己那条里覆写回 0。
            when(mapper.transition(any(), anyString(), anyString(), anyString())).thenAnswer(invocation -> {
                trace.add("transition:" + invocation.getArgument(1, String.class)
                    + "->" + invocation.getArgument(2, String.class));
                return 1;
            });
            when(mapper.markTerminal(any(), anyString(), anyString())).thenAnswer(invocation -> {
                trace.add("markTerminal:" + invocation.getArgument(1, String.class));
                return 1;
            });
            when(mapper.renewExpiresAt(any(), any(LocalDateTime.class))).thenReturn(1);
            when(mapper.updateById(any(Sandbox.class))).thenReturn(1);
            lifecycle = new SandboxLifecycle(mapper, clusterPool, gateway, checker, properties,
                connCode -> cluster());
        }
    }

    @BeforeEach
    void setUp() {
        harness = new Harness();
        mapper = harness.mapper;
        clusterPool = harness.clusterPool;
        checker = harness.checker;
        gateway = harness.gateway;
        properties = harness.properties;
        trace = harness.trace;
        lifecycle = harness.lifecycle;
    }

    private static K8sCluster cluster() {
        K8sCluster row = new K8sCluster();
        row.setConnCode("orbstack");
        row.setDefaultNamespace("");
        return row;
    }

    private static Sandbox existing(String state) {
        Sandbox sandbox = new Sandbox();
        sandbox.setId(5L);
        sandbox.setAgentId(3L);
        sandbox.setUserId(1L);
        sandbox.setConnCode("orbstack");
        sandbox.setNamespace("palink-sandbox");
        sandbox.setPodName("sbx-a3-s5");
        sandbox.setPodUid("uid-5");
        sandbox.setImage("palink-sandbox-dev:local");
        sandbox.setCpuMillis(1000);
        sandbox.setMemoryMb(1024);
        sandbox.setState(state);
        sandbox.setExpiresAt(LocalDateTime.now().plusMinutes(5));
        return sandbox;
    }

    /**
     * acquire 的每一条退出都要过这一关：除了"交出一个 RUNNING 沙盒"，任何一种失败都不许
     * 在 cue_sandbox 里留下非终态行——那一行就是 {@code uk_agent_active} 占着的额度，
     * 留着它这个 Agent 以后每次 acquire 都会撞上"已经有一条活沙盒"，而那条谁也不会来收。
     *
     * <p>单测里问不到数据库，能问的是 Mapper：插过的每一行都必须再被 {@code markTerminal} 一次。
     *
     * @param mapper 这一轮的账本
     */
    private static void assertNoNonTerminalRowBehind(SandboxMapper mapper) {
        ArgumentCaptor<Sandbox> inserted = ArgumentCaptor.forClass(Sandbox.class);
        verify(mapper, atLeast(0)).insert(inserted.capture());
        if (inserted.getAllValues().isEmpty()) {
            return;        // 一行都没插过（架构不合、集群满）：本来就没有东西可留
        }
        ArgumentCaptor<Long> terminalIds = ArgumentCaptor.forClass(Long.class);
        verify(mapper, atLeastOnce()).markTerminal(terminalIds.capture(), anyString(), anyString());
        assertThat(inserted.getAllValues()).extracting(Sandbox::getId)
            .as("插过的行必须都打上终态")
            .isSubsetOf(terminalIds.getAllValues());
    }

    @Test
    void 已有非终态沙盒时复用它并顺延回收时刻() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(existing(SandboxStates.RUNNING));

        Sandbox result = lifecycle.acquire(3L, 1L, 7L);

        assertThat(result.getId()).isEqualTo(5L);
        verify(mapper).renewExpiresAt(eq(5L), any(LocalDateTime.class));
        verify(clusterPool, never()).pick(any(SandboxProfile.class));
        assertThat(gateway.calls).doesNotContain("create");
        // task_id 只以补丁行更新：NOT_NULL 策略下非 null 列才进 SET，整行递回去等于把状态也重写一遍
        ArgumentCaptor<Sandbox> patch = ArgumentCaptor.forClass(Sandbox.class);
        verify(mapper).updateById(patch.capture());
        assertThat(patch.getValue().getId()).isEqualTo(5L);
        assertThat(patch.getValue().getTaskId()).isEqualTo(7L);
        assertThat(patch.getValue().getState()).isNull();
        assertThat(patch.getValue().getPodName()).isNull();
    }

    @Test
    void 没有沙盒时先占位再建Pod最后置RUNNING() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);

        Sandbox result = lifecycle.acquire(3L, 1L, 7L);

        assertThat(gateway.calls).containsExactly("create", "ready");
        assertThat(result.getState()).isEqualTo(SandboxStates.RUNNING);
        // 两步迁移都走带前置条件的 transition，且 stop_reason 传空串（正常路径没有原因）
        verify(mapper).transition(any(), eq(SandboxStates.RESERVED), eq(SandboxStates.STARTING), eq(""));
        verify(mapper).transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RUNNING), eq(""));

        ArgumentCaptor<Sandbox> row = ArgumentCaptor.forClass(Sandbox.class);
        verify(mapper).insert(row.capture());
        Sandbox reserved = row.getValue();
        // 落库当时的快照（state/pod_uid/expires_at 会被同一个对象继续改，事后读不到当时那份）
        assertThat(harness.insertedStates).containsExactly(SandboxStates.RESERVED);
        assertThat(harness.insertedPodUids).containsExactly("");
        assertThat(trace).contains("insert:RESERVED");
        // RESERVED 先落库、建 Pod 之前不持有事务：spec §3.3 的"锁外建 Pod"
        assertThat(trace.indexOf("insert:RESERVED")).isLessThan(trace.indexOf("create"));
        assertThat(reserved.getAgentId()).isEqualTo(3L);
        assertThat(reserved.getUserId()).isEqualTo(1L);
        assertThat(reserved.getTaskId()).isEqualTo(7L);
        assertThat(reserved.getConnCode()).isEqualTo("orbstack");
        // 集群的 default_namespace 是空串 → 用 palink.sandbox.namespace
        assertThat(reserved.getNamespace()).isEqualTo("palink-sandbox");
        // 同 Agent 重建时名字必须不同（K8s 里同名会撞），形状 sbx-a{agentId}-{时间短码}
        assertThat(reserved.getPodName()).matches("sbx-a3-[0-9a-z]+");
        assertThat(reserved.getPodName()).hasSizeLessThan(64);       // cue_sandbox.pod_name 是 VARCHAR(63)
        assertThat(reserved.getImage()).isEqualTo("palink-sandbox-dev:local");
        assertThat(reserved.getCpuMillis()).isEqualTo(1000);
        assertThat(reserved.getMemoryMb()).isEqualTo(1024);
        assertThat(reserved.getStopReason()).isEmpty();
        // expires_at 建时 = now + 档位最长存活；它必须容得下"一次建立的最坏耗时"，
        // 否则回收器会在还在建 Pod 的那一轮里把这条 RESERVED 收成 LOST。
        assertThat(harness.insertedExpiresAt.get(0)).isAfterOrEqualTo(
            LocalDateTime.now().plusSeconds(SandboxProfile.DEV.maxLifetimeSeconds() - 5));
        assertThat(harness.insertedExpiresAt.get(0)).isAfter(
            LocalDateTime.now().plusSeconds(SandboxLifecycle.startingBudgetSeconds(properties)));
        // waitReady 拿到的是配置那一份墙上时间预算，不许在这里偷偷抠小
        assertThat(gateway.readyTimeoutSeconds).isEqualTo(properties.getPodReadyTimeoutSeconds());
        // pod_uid 必须落库：回收器对账靠它认"同名但不是同一个 Pod"
        assertThat(result.getPodUid()).isEqualTo("uid-new");
        ArgumentCaptor<Sandbox> updates = ArgumentCaptor.forClass(Sandbox.class);
        verify(mapper, atLeastOnce()).updateById(updates.capture());
        assertThat(updates.getAllValues()).anySatisfy(patch -> {
            assertThat(patch.getPodUid()).isEqualTo("uid-new");
            assertThat(patch.getState()).as("状态只由 transition 改，补丁行不许顺手带 state").isNull();
        });
    }

    @Test
    void 建Pod失败时转FAILED让额度消失且不换集群重试() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreate = new IllegalStateException("422 insufficient cpu");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("insufficient cpu");

        verify(clusterPool, times(1)).pick(any(SandboxProfile.class));   // 只挑一次，不重试
        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), anyString());
        assertNoNonTerminalRowBehind(mapper);
        // 没建成的 Pod 不存在，也就没有可删的；更不许换个集群再建一个
        assertThat(gateway.calls).containsExactly("create");
    }

    @Test
    void healthz不通时把日志尾部写进停止原因() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failReady = new SandboxUnavailableException("Pod ready 但 /healthz 不通；日志尾部=x");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(SandboxUnavailableException.class);

        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), contains("healthz"));
        // 日志尾部是网关放进异常消息的（Fabric8SandboxGateway.waitReady 的每条失败消息都自带
        // "；日志尾部="），生命周期必须原样带进 stop_reason，不许换成一句模板话——
        // 换成模板话时这条断言就红，而"healthz"三个字照样在（那句模板话里也有）。
        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), contains("日志尾部=x"));
        assertNoNonTerminalRowBehind(mapper);
        // 建都建不完的沙盒不许留在集群里：行已经终态、账上不再计容量，容器却还在吃节点
        assertThat(gateway.calls).contains("delete");
    }

    @Test
    void 镜像缺架构时根本不去建Pod() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(checker.check(anyString()))
            .thenReturn(new ImageManifestChecker.Result(false, "ARCH_MISSING: 缺 linux/arm64"));

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("ARCH_MISSING")
            .hasMessageContaining("palink-sandbox-dev:local");

        assertThat(gateway.calls).isEmpty();
        verify(clusterPool, never()).pick(any(SandboxProfile.class));
        verify(mapper, never()).insert(any(Sandbox.class));
        assertNoNonTerminalRowBehind(mapper);
    }

    @Test
    void 架构拒绝的话里没点镜像名时补上而已经点了就不重复() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(checker.check(anyString())).thenReturn(new ImageManifestChecker.Result(false,
            "ARCH_MISSING: 镜像 palink-sandbox-dev:local 缺 linux/amd64、linux/arm64"));

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> lifecycle.acquire(3L, 1L, 7L), SandboxUnavailableException.class);

        assertThat(thrown).isNotNull();
        assertThat(occurrences(thrown.getMessage(), "palink-sandbox-dev:local"))
            .as("多架构那句本来就点了镜像名，再补一遍等于给 stop_reason 添噪声").isEqualTo(1);
    }

    @Test
    void 集群挑不出来时报沙箱不可用而不是裸的池异常() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(clusterPool.pick(any(SandboxProfile.class)))
            .thenThrow(ClusterExhaustedException.withoutEligibleCluster(
                List.of("orbstack 没启用（status=DISABLED）")));

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("没启用")
            .hasCauseInstanceOf(ClusterExhaustedException.class);

        verify(mapper, never()).insert(any(Sandbox.class));
        assertNoNonTerminalRowBehind(mapper);
    }

    @Test
    void 转RUNNING时被回收器抢走就不交出这个沙盒() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(mapper.transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RUNNING), anyString()))
            .thenReturn(0);

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("并发改走");

        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), anyString());
        assertNoNonTerminalRowBehind(mapper);
    }

    /** 顺延与打终态收的都是 {@code active_flag = 1}，返回 0 的读法由实现决定（见 {@code tryRenew} 的注释）。 */
    @Test
    void 建到一半被回收器收走时不交出RUNNING沙盒() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        // 两步 CAS 都成功（transition 桩返回 1），但紧跟着的 expires_at 顺延落在 0 行上：
        // 那意思是"就在我们把这行标成 RUNNING 的同一瞬间，它已经不在非终态里了"
        when(mapper.renewExpiresAt(any(), any(LocalDateTime.class))).thenReturn(0);

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("并发改走");

        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), anyString());
        assertNoNonTerminalRowBehind(mapper);
    }

    @Test
    void 复用撞上并发回收时不交出已经终态的沙盒() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(existing(SandboxStates.RUNNING));
        when(mapper.renewExpiresAt(any(), any(LocalDateTime.class))).thenReturn(0);

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("并发");

        // 顺延落在 active_flag=1 上，返回 0 就是"这行已经不在非终态里了"：
        // 此时既不交出去，也不往一条终态行上写 task_id（那会抹掉它进终态的那次任务）
        verify(mapper, never()).updateById(any(Sandbox.class));
        assertThat(gateway.calls).isEmpty();
    }

    @Test
    void 别人用户的与还没就绪的行都不由acquire交出() {
        Sandbox foreign = existing(SandboxStates.RUNNING);
        foreign.setUserId(99L);
        when(mapper.selectActiveByAgent(3L)).thenReturn(foreign);

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("用户");
        verify(mapper, never()).renewExpiresAt(any(), any(LocalDateTime.class));

        when(mapper.selectActiveByAgent(3L)).thenReturn(existing(SandboxStates.STARTING));
        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining(SandboxStates.STARTING);
        assertThat(gateway.calls).as("还在建的沙盒不许顺手拿去执行").isEmpty();
    }

    @Test
    void 并发的另一方先占住RESERVED时本次让位也不留行() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(mapper.insert(any(Sandbox.class))).thenThrow(new DuplicateKeyException("uk_agent_active 撞了"));

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("并发占位");

        // 输的那一方压根没建过 Pod；也【不许】markTerminal——那一行归赢的那一方，
        // 把它打成 FAILED 等于把别人正在建的沙盒判死。
        // 这里不走 assertNoNonTerminalRowBehind：唯一键拒掉的 insert 也被 Mockito 记成一次调用，
        // 用捕获器数会把它当成"库里留了一行"，而库里那一行是赢家的。
        assertThat(gateway.calls).isEmpty();
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
    }

    @Test
    void 网关里炸出Error也要收尾并原样抛出() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreateError = new NoClassDefFoundError("sandbox agent 依赖不在镜像里");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(NoClassDefFoundError.class);

        // 与 Task 9 的 AgentRunner 同一口径：Error 也必须把行收掉再抛出去，
        // 否则 uk_agent_active 会被一条 STARTING 行永久卡住，而栈里看不见这件事
        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), anyString());
        assertNoNonTerminalRowBehind(mapper);
    }

    @Test
    void currentFor只查不建() {
        Sandbox running = existing(SandboxStates.RUNNING);
        when(mapper.selectActiveByAgent(3L)).thenReturn(running);

        assertThat(lifecycle.currentFor(3L)).isSameAs(running);
        assertThat(gateway.calls).isEmpty();
        verify(clusterPool, never()).pick(any(SandboxProfile.class));

        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        assertThat(lifecycle.currentFor(3L)).isNull();
    }

    @Test
    void release删Pod并打终态() {
        Sandbox sandbox = existing(SandboxStates.RUNNING);

        lifecycle.release(sandbox, "任务结束");

        assertThat(gateway.calls).contains("delete");
        verify(mapper).markTerminal(5L, SandboxStates.RELEASED, "任务结束");
        verify(mapper).transition(5L, SandboxStates.RUNNING, SandboxStates.RELEASING, "任务结束");
        // RELEASING 必须排在删 Pod 之前：中途死掉时回收器看见的是"正在停"，不是"还在跑"
        assertThat(trace).containsExactly("transition:RUNNING->RELEASING", "delete", "markTerminal:RELEASED");
        assertThat(sandbox.getState()).isEqualTo(SandboxStates.RELEASED);
    }

    @Test
    void release对已经终态的行是幂等的() {
        Sandbox sandbox = existing(SandboxStates.RUNNING);

        lifecycle.release(sandbox, "任务结束");
        lifecycle.release(sandbox, "任务结束");   // 从 finally 里再走一次是常态

        assertThat(gateway.calls).containsExactly("delete");
        verify(mapper, times(1)).markTerminal(any(), eq(SandboxStates.RELEASED), anyString());
        verify(mapper, times(1)).transition(any(), eq(SandboxStates.RUNNING), eq(SandboxStates.RELEASING),
            anyString());
    }

    @Test
    void release碰到已经终态的行什么都不做() {
        lifecycle.release(existing(SandboxStates.LOST), "任务结束");

        assertThat(gateway.calls).isEmpty();
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        verify(mapper, never()).transition(any(), anyString(), anyString(), anyString());
    }

    @Test
    void 删Pod失败时release不抛出去并且照样打终态() {
        gateway.failDelete = new SandboxUnavailableException(SandboxFailureException.Reason.POD_API_FAILURE,
            "删除 Pod 失败：RBAC 没给 pods/proxy");

        lifecycle.release(existing(SandboxStates.RUNNING), "任务结束");

        // 它跑在调用方的 finally 里：这里抛出去就会把真正的原因顶掉
        verify(mapper).markTerminal(5L, SandboxStates.RELEASED, "任务结束");
    }

    @Test
    void 终态沙盒不能被继续用() {
        Sandbox sandbox = existing(SandboxStates.RELEASED);

        assertThatThrownBy(() -> lifecycle.exec(sandbox, "ls", null))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("已终态");

        assertThat(gateway.calls).isEmpty();
        verify(mapper, never()).renewExpiresAt(any(), any(LocalDateTime.class));
    }

    @Test
    void 每次执行都顺延回收时刻() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(existing(SandboxStates.RUNNING));
        Sandbox sandbox = lifecycle.acquire(3L, 1L, 7L);

        lifecycle.exec(sandbox, "python3 a.py", 30L);

        assertThat(gateway.calls).contains("exec:python3 a.py");
        verify(mapper, atLeast(2)).renewExpiresAt(eq(5L), any(LocalDateTime.class));
        // 模型可以要更短的超时，不能要更长（超过配置那一档就按配置的钳）
        assertThat(gateway.execTimeoutSeconds).isEqualTo(30L);
        lifecycle.exec(sandbox, "ls", null);
        assertThat(gateway.execTimeoutSeconds).isEqualTo(properties.getExecTimeoutSeconds());
        lifecycle.exec(sandbox, "sleep 99999", 99_999L);
        assertThat(gateway.execTimeoutSeconds).isEqualTo(properties.getExecTimeoutSeconds());
    }

    @Test
    void 指令级失败既不判沙盒死亡也不被吞掉() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(existing(SandboxStates.RUNNING));
        Sandbox sandbox = lifecycle.acquire(3L, 1L, 7L);
        gateway.failExec = new SandboxInstructionException(400, "/exec", "路径越界：..", false);

        Throwable thrown = catchThrowable(() -> lifecycle.exec(sandbox, "cat ../../etc/passwd", 30L));

        assertThat(thrown).isInstanceOf(SandboxInstructionException.class);
        assertThat(thrown).isNotInstanceOf(SandboxUnavailableException.class);
        assertThat(thrown).hasMessageContaining("路径越界");
        // 不 launder：一个少打一个字符的指令不该变成"这个沙箱没了"
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        verify(mapper, never()).transition(any(), anyString(), eq(SandboxStates.FAILED), anyString());
        assertThat(gateway.calls).doesNotContain("delete", "create");
    }

    @Test
    void 沙箱级执行失败原样抛出但不越权判死() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(existing(SandboxStates.RUNNING));
        Sandbox sandbox = lifecycle.acquire(3L, 1L, 7L);
        gateway.failExec = new SandboxUnavailableException(SandboxFailureException.Reason.API_SERVER_STATUS,
            "/exec", 404, "集群 orbstack Pod sbx-a3-s5 已经不在了");

        SandboxUnavailableException thrown = catchThrowableOfType(
            () -> lifecycle.exec(sandbox, "ls", 30L), SandboxUnavailableException.class);

        assertThat(thrown).isNotNull().hasMessageContaining("sbx-a3-s5");
        // 不吞：档位与状态码这些结构化字段都还在原异常上，Task 15 分档靠的是字段而不是消息字串
        assertThat(thrown.reason()).isEqualTo(SandboxFailureException.Reason.API_SERVER_STATUS);
        assertThat(thrown.httpStatus()).isEqualTo(404);
        // 也不越权：404 可能是 RBAC 没配 pods/proxy（表现成"每个沙箱都死了"），
        // "这个 Pod 真没了"由对账（Task 14）判，不在执行路径上顺手 FAILED 或重建
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        verify(mapper, never()).transition(any(), anyString(), eq(SandboxStates.FAILED), anyString());
        assertThat(gateway.calls).doesNotContain("delete", "create");
    }

    @Test
    void 文件三个方法按网关的新形状转发并顺延() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(existing(SandboxStates.RUNNING));
        Sandbox sandbox = lifecycle.acquire(3L, 1L, 7L);

        SandboxGateway.FileContent content = lifecycle.readFile(sandbox, "a.py");
        SandboxGateway.FileListing listing = lifecycle.listFiles(sandbox, ".");
        lifecycle.writeFile(sandbox, "b.py", "print(1)");

        // truncated 是"这段输出是不是全文"的唯一权威，转发时丢掉就等于让模型把片段当全文
        assertThat(content.content()).isEqualTo("x");
        assertThat(content.truncated()).isTrue();
        assertThat(listing.entries()).extracting(SandboxFileEntry::name).containsExactly("a.py");
        assertThat(listing.truncated()).isTrue();
        assertThat(gateway.calls).containsExactly("read:a.py", "list:.", "write:b.py");
        // acquire 复用那一次 + 三次文件调用各顺延一次
        verify(mapper, atLeast(4)).renewExpiresAt(eq(5L), any(LocalDateTime.class));
    }

    @Test
    void acquire的每一条非RUNNING退出都不留下非终态行() {
        Map<String, Consumer<Harness>> exits = new LinkedHashMap<>();
        exits.put("镜像架构不合", h -> when(h.checker.check(anyString()))
            .thenReturn(new ImageManifestChecker.Result(false, "ARCH_MISSING: 缺 linux/arm64")));
        exits.put("集群挑不出", h -> when(h.clusterPool.pick(any(SandboxProfile.class)))
            .thenThrow(ClusterExhaustedException.withoutEligibleCluster(List.of("orbstack 没启用"))));
        exits.put("建Pod失败", h -> h.gateway.failCreate = new IllegalStateException("422 资源不够"));
        exits.put("等就绪失败", h -> h.gateway.failReady =
            new SandboxUnavailableException(SandboxFailureException.Reason.POD_NOT_READY, "等待就绪失败"));
        exits.put("转RUNNING被抢走", h -> when(h.mapper.transition(any(),
            eq(SandboxStates.STARTING), eq(SandboxStates.RUNNING), anyString())).thenReturn(0));
        exits.put("网关炸出Error", h -> h.gateway.failCreateError =
            new NoClassDefFoundError("依赖不在镜像里"));

        for (Map.Entry<String, Consumer<Harness>> exit : exits.entrySet()) {
            Harness h = new Harness();
            when(h.mapper.selectActiveByAgent(3L)).thenReturn(null);
            exit.getValue().accept(h);

            Throwable thrown = catchThrowable(() -> h.lifecycle.acquire(3L, 1L, 7L));
            assertThat(thrown).as(exit.getKey() + "：要么交出 RUNNING，要么抛沙箱级失败").isNotNull();
            assertNoNonTerminalRowBehind(h.mapper);
        }
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while (text != null && from < text.length()) {
            int at = text.indexOf(needle, from);
            if (at < 0) {
                break;
            }
            count++;
            from = at + needle.length();
        }
        return count;
    }
}
