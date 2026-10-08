package com.virtheart.palink.core.sandbox;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.virtheart.palink.core.k8s.ClusterExhaustedException;
import com.virtheart.palink.core.k8s.ClusterPool;
import com.virtheart.palink.core.k8s.NodeCapacityReader.Allocatable;
import com.virtheart.palink.core.sandbox.SandboxGateway.SandboxFileEntry;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.SandboxMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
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
 * 等就绪转 RUNNING、建失败的收尾分两档（Ruling 41：spec §3.3 与 §6 的并集，判据是
 * <b>这次调用能不能证明集群里没有 Pod 对象</b>）：
 * 证得出的（客户端根本没建起来 = 请求没发出去、API Server 明确回 4xx = 请求被处理过并被拒）转 FAILED，
 * 额度立刻消失；证不出来的（没有状态码、5xx、连接级、压根不是 SandboxFailureException 的东西——含 Error）
 * 转 RELEASING 留下非终态钩子，交回收器（Task 14）按 pod_name 对账；
 * 等就绪失败时 Pod 确实存在，按 §6 转 FAILED 并带日志尾部。
 * 建 Pod 超时【不】换集群重试（否则一次超时会留下两个集群各一个容器）。
 *
 * <p>"不复用别人的行"这条也在：acquire 只按本 agentId 查，userId 用于跨用户拒绝。
 * 沙盒是 Agent 独占资源，串到别人那去等于把两个 Agent 的记忆接在同一个文件系统上。
 *
 * <p>另外三条是这一层最贵的事实，各自有专门的测试，不靠注释维持：
 * <ol>
 *   <li><b>任何不是"交出一个 RUNNING 沙盒"的退出，都不许在 cue_sandbox 里留下一条没人认领的行</b>
 *       （{@link #acquire的每一条非RUNNING退出要么打上终态要么留RELEASING()}）。那一行就是 {@code uk_agent_active}
 *       的额度本体，留下它等于把这个 Agent 永久卡死。Ruling 41 之后这条有两档：打上终态，
 *       <b>或</b>（且只在"建 Pod 结果未知"那一档）留下 RELEASING——留 RELEASING 是有意的：
 *       FAILED 会把行从 {@code sumActiveUsage} 里摘掉，而那一刻容器可能还活着，
 *       代价是这个 Agent 在回收器收掉它之前拿不到新沙盒（spec §3.3 接受这个窗口）。</li>
 *   <li><b>状态迁移一律走带前置条件的 {@code transition(...)}</b>，返回 0 就是"被并发改走了"，
 *       必须当场发现、当场不接管（{@link #转RUNNING时被回收器抢走就不交出这个沙盒()}、
 *       {@link #转STARTING时被抢走就根本不去建Pod()}）。</li>
 *   <li><b>exec 的两档失败分开处置</b>：4xx 是指令级，原样抛回、不判沙盒死亡；
 *       5xx/连接级是沙箱级，也原样抛回，但"这个 Pod 真没了"由对账判定，不在这里顺手重建。</li>
 * </ol>
 *
 * <p>桩的形状有一处必须说明：{@code transition}/{@code markTerminal}/{@code renewExpiresAt} 都是
 * 返回影响行数的守卫式更新，而 Mockito 对没桩过的 int 方法返回 0——实现会把 0 读成"被并发改走"。
 * 所以 {@link Harness} 把"没人抢"这件事显式桩成 1，要演并发抢先的测试再各自覆写回 0。
 *
 * <p>{@code release} 跑在调用方的 {@code finally} 里，四条写一个都不许外抛（Ruling 40），
 * 而"库里那一行还归不归我管"只能从 {@code markTerminal} 的返回值看（M4）：返回 0 时内存里那份
 * 不许改成终态，因为 Task 15 会拿着这个对象跨调用继续用、{@code requireRunning} 读的就是内存状态。
 */
class SandboxLifecycleTest {

    /** 失败路径本来就要打 warn/error；把这一层的日志收进内存而不是刷进裸跑输出（同 NodeCapacityReaderTest 的做法）。 */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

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

        /**
         * 删过的那些 Pod 句柄（{@code calls} 里只写着"delete"，看不出删的是哪个 Pod）。
         * Ruling 41 情形 3 要断言的正是"没有句柄也按行自己的 namespace/pod_name 删一次"。
         */
        final List<SandboxHandle> deleted = new ArrayList<>();

        private final List<String> trace;

        RuntimeException failCreate;

        RuntimeException failReady;

        RuntimeException failExec;

        RuntimeException failDelete;

        /** {@code NoClassDefFoundError} 那一档：Error 不是 RuntimeException，字段得分开。 */
        Error failCreateError;

        /** 同上，但落在尽力删除那一步：Ruling 45② 要的就是"第二个 Error 不许顶掉第一个"。 */
        Error failDeleteError;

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
            deleted.add(handle);
            record("delete");
            if (failDeleteError != null) {
                throw failDeleteError;
            }
            if (failDelete != null) {
                throw failDelete;
            }
        }

        /**
         * 这两个方法本层一次都不该调（复核 M11）。桩成"当场炸"而不是返回一个好值：
         * {@code podGone} 是回收器（Task 14）的活儿，{@code tailLogs} 的内容已由网关拼进失败消息
         * （{@code ；日志尾部=}），再取一次只会把同一段 400 字符塞进 512 字符的列两遍。
         */
        @Override
        public boolean podGone(K8sCluster cluster, SandboxHandle handle) {
            throw new AssertionError("生命周期不该问 podGone：Pod 在不在由对账（Task 14）判");
        }

        @Override
        public String tailLogs(K8sCluster cluster, SandboxHandle handle, int lines) {
            throw new AssertionError("生命周期不该自己取日志尾部：网关的失败消息里已经带了");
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

        /** pod_name 也在落库当时取：情形 3 的删除只能按这一列做，事后读会被同一个对象改掉的字段不可信。 */
        private final List<String> insertedPodNames = new ArrayList<>();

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
                insertedPodNames.add(row.getPodName());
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
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);     // 失败路径的 warn/error 只进内存列表，不把带栈的日志刷进裸跑输出
        harness = new Harness();
        mapper = harness.mapper;
        clusterPool = harness.clusterPool;
        checker = harness.checker;
        gateway = harness.gateway;
        properties = harness.properties;
        trace = harness.trace;
        lifecycle = harness.lifecycle;
    }

    @AfterEach
    void detachAppender() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(SandboxLifecycle.class);
    }

    /** 这一轮打出来的日志正文：只有"返回值问不到"的那几档（markTerminal 打上 0 行、库写不进去）才用它。 */
    private List<String> loggedMessages() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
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
     * 在 cue_sandbox 里留下一条<b>没人认领</b>的行——那一行就是 {@code uk_agent_active} 占着的额度，
     * 留着它这个 Agent 以后每次 acquire 都会撞上"已经有一条活沙盒"，而那条谁也不会来收。
     *
     * <p>Ruling 41 之后这一关有两档出口：打上终态，<b>或</b>（且只在"建 Pod 结果未知"那一档）
     * 把行转成 RELEASING。后一档不是放水：FAILED 是终态，会把这一行从 {@code sumActiveUsage}
     * （{@code SandboxMapper.java} 的 {@code active_flag = 1}）里摘掉，而那一刻容器可能还活着——
     * 账上看不见的容器最危险。RELEASING 留住非终态行，回收器（Task 14）才能按 pod_name 对上号；
     * 代价是这个 Agent 在那之前拿不到新沙盒，而这是 spec §3.3 明确接受的窗口。
     *
     * <p>单测里问不到数据库，能问的是 Mapper：插过的每一行都必须要么再被 {@code markTerminal} 一次、
     * 要么被 {@code transition(…, RELEASING, …)} 一次。
     *
     * @param mapper         这一轮的账本
     * @param allowReleasing 这条退出是不是"结果未知"那一档（只有它允许留 RELEASING，其余一档都不许）
     */
    private static void assertNoNonTerminalRowBehind(SandboxMapper mapper, boolean allowReleasing) {
        ArgumentCaptor<Sandbox> inserted = ArgumentCaptor.forClass(Sandbox.class);
        verify(mapper, atLeast(0)).insert(inserted.capture());
        if (inserted.getAllValues().isEmpty()) {
            return;        // 一行都没插过（架构不合、集群满）：本来就没有东西可留
        }
        ArgumentCaptor<Long> terminalIds = ArgumentCaptor.forClass(Long.class);
        verify(mapper, atLeast(0)).markTerminal(terminalIds.capture(), anyString(), anyString());
        List<Long> releasingIds = releasingTransitionIds(mapper);
        if (!allowReleasing) {
            assertThat(releasingIds)
                .as("只有建 Pod 结果未知那一档（Ruling 41 情形 3）才许留 RELEASING 行")
                .isEmpty();
        }
        for (Sandbox row : inserted.getAllValues()) {
            assertThat(terminalIds.getAllValues().contains(row.getId()) || releasingIds.contains(row.getId()))
                .as("行 " + row.getId() + " 既没打上终态也没转成 RELEASING")
                .isTrue();
        }
    }

    /** 旧口径（只认终态）：除"建 Pod 结果未知"以外的每一条退出都走这一条。 */
    private static void assertNoNonTerminalRowBehind(SandboxMapper mapper) {
        assertNoNonTerminalRowBehind(mapper, false);
    }

    /** 被 {@code transition(…, RELEASING, …)} 转走的那些行 id。 */
    private static List<Long> releasingTransitionIds(SandboxMapper mapper) {
        ArgumentCaptor<Long> ids = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        verify(mapper, atLeast(0)).transition(ids.capture(), anyString(), to.capture(), anyString());
        List<Long> kept = new ArrayList<>();
        for (int i = 0; i < to.getAllValues().size(); i++) {
            if (SandboxStates.RELEASING.equals(to.getAllValues().get(i))) {
                kept.add(ids.getAllValues().get(i));
            }
        }
        return kept;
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

    /**
     * Ruling 41 情形 2：API Server 明确回 4xx —— 请求被处理过并被拒了，所以这一趟<b>能</b>断定
     * 集群里没有 Pod 对象，转 FAILED 让额度立刻消失。
     *
     * <p>原 brief 这条桩的是裸 {@code IllegalStateException("422 insufficient cpu")}，
     * 而"422"只在措辞里、没有任何结构化状态码，按 Ruling 41 属于情形 3（结果未知 → RELEASING）；
     * 换成网关那一条带 422 的沙箱级异常，测的才是这一档真正的判据（{@code httpStatus()}，不是消息字串）。
     */
    @Test
    void 建Pod失败时转FAILED让额度消失且不换集群重试() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreate = new SandboxUnavailableException(SandboxFailureException.Reason.POD_API_FAILURE,
            "/pods", 422, "创建 Pod 失败：insufficient cpu");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("insufficient cpu");

        verify(clusterPool, times(1)).pick(any(SandboxProfile.class));   // 只挑一次，不重试
        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), anyString());
        assertNoNonTerminalRowBehind(mapper);
        // 没建成的 Pod 不存在，也就没有可删的；更不许换个集群再建一个
        assertThat(gateway.calls).containsExactly("create");
    }

    /** Ruling 41 情形 3 的另一半：结果未知（这里连 HTTP 语义都没有）时不许转 FAILED。 */
    @Test
    void 建Pod抛出裸的JDK异常时结果未知所以转RELEASING并按pod_name删一次() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreate = new IllegalStateException("Socket timeout while creating the pod");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("Socket timeout");

        // 转成 RELEASING（沿用既有那条 transition，不新增 SQL），并【不】markTerminal：
        // FAILED 会把行从 sumActiveUsage 里摘掉，而这个容器可能真的还活着
        verify(mapper).transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RELEASING),
            contains("Socket timeout"));
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertNoNonTerminalRowBehind(mapper, true);
        // 没有句柄也知道删哪个：pod_name 是 reserve() 在建 Pod 之前写进行里的那一列
        assertThat(gateway.deleted).singleElement().satisfies(handle -> {
            assertThat(handle.namespace()).isEqualTo("palink-sandbox");
            assertThat(handle.podName()).isEqualTo(harness.insertedPodNames.get(0));
        });
    }

    /** 连接级失败（{@code TRANSPORT_FAILURE}，没有状态码）同样是"结果未知"：请求可能已经到 etcd 了。 */
    @Test
    void 建Pod是连接级失败时也按结果未知处理转RELEASING() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreate = new SandboxUnavailableException(SandboxFailureException.Reason.TRANSPORT_FAILURE,
            "连接被重置");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(SandboxUnavailableException.class);

        verify(mapper).transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RELEASING), anyString());
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(gateway.deleted).singleElement()
            .satisfies(handle -> assertThat(handle.podName()).isEqualTo(harness.insertedPodNames.get(0)));
    }

    /** 5xx 是 API Server 自己倒了，不是"请求被拒"——它证明不了没有 Pod。 */
    @Test
    void 建Pod被API_Server回5xx时转RELEASING而不是FAILED() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreate = new SandboxUnavailableException(SandboxFailureException.Reason.API_SERVER_STATUS,
            "/pods", 500, "创建 Pod 失败：etcd unavailable");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(SandboxUnavailableException.class);

        verify(mapper).transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RELEASING), anyString());
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
    }

    /**
     * Ruling 41 情形 1：客户端根本没建起来 = 一个字节都没发出去，这才敢断定没有 Pod。
     * 这一档如果也转 RELEASING，就是拿"对账钩子"当挡箭牌，把一条明明可以立刻还额度的行压到 1800 秒。
     */
    @Test
    void 建Pod时客户端就没建起来时转FAILED因为请求根本没发出去() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreate = new SandboxUnavailableException(SandboxFailureException.Reason.CLIENT_UNAVAILABLE,
            "集群 orbstack 的客户端建不起来");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("客户端建不起来");

        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), anyString());
        verify(mapper, never()).transition(any(), anyString(), eq(SandboxStates.RELEASING), anyString());
        assertNoNonTerminalRowBehind(mapper);
        // 一个请求都没发出去，也就没有任何东西要删
        assertThat(gateway.calls).containsExactly("create");
        assertThat(gateway.deleted).isEmpty();
    }

    /**
     * Ruling 41 情形 4：createPod 已经返回过句柄，Pod 确实存在——这一档不归"结果未知"管，
     * 照 §6 打 FAILED（额度还回去）并把日志尾部带进 stop_reason，再自己把半成品删掉。
     */
    @Test
    void 建Pod成功后等就绪失败时Pod确实存在所以照旧打FAILED并删掉那个句柄() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failReady = new SandboxUnavailableException(SandboxFailureException.Reason.HEALTHZ_NOT_READY,
            "Pod ready 但 /healthz 不达标（没答话，15 秒的窗口已用完）；日志尾部=ModuleNotFoundError");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(SandboxUnavailableException.class);

        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), contains("ModuleNotFoundError"));
        verify(mapper, never()).transition(any(), anyString(), eq(SandboxStates.RELEASING), anyString());
        // 删的是 createPod 交回来的那一个句柄（带 uid），不是按名字猜的
        assertThat(gateway.deleted).singleElement().satisfies(handle ->
            assertThat(handle.podUid()).isEqualTo("uid-new"));
    }

    /**
     * 复核 M1：{@code RESERVED→STARTING} 返回 0 时<b>绝不能</b>再往下走建 Pod。
     * 这一条以前是空的：删掉实现里第一个 {@code requireTransition} 检查，24 条测试全绿，
     * 而后果是"在一行已经不归我们管的行上建出一个 Pod"。
     */
    @Test
    void 转STARTING时被抢走就根本不去建Pod() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(mapper.transition(any(), eq(SandboxStates.RESERVED), eq(SandboxStates.STARTING), anyString()))
            .thenReturn(0);

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("并发改走");

        assertThat(gateway.calls).as("行已经不是我们的了，一个 Pod 都不许建").isEmpty();
        // 这一步在 createPod 之前，请求根本没发出去 → 按 FAILED 收尾（不是 RELEASING）
        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), anyString());
        assertNoNonTerminalRowBehind(mapper);
    }

    /**
     * Ruling 40 + M4：{@code markTerminal} 返回 0 意思是"这一行已经不归我管"（类注释就是这么写的）。
     * 建失败的收尾那一档里那个对象交不出去，所以能问的只有日志——它必须说清是"0 行"而不是不打任何标记，
     * 否则运维看见 {@code FAILED} 三个字就会以为库里那行已经收掉了。
     */
    @Test
    void 建沙盒失败而markTerminal打上0行时日志要说清这一行没被收掉() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(mapper.markTerminal(any(), anyString(), anyString())).thenReturn(0);
        gateway.failCreate = new SandboxUnavailableException(SandboxFailureException.Reason.POD_API_FAILURE,
            "/pods", 403, "创建 Pod 失败：pods is forbidden");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(SandboxUnavailableException.class);

        assertThat(loggedMessages()).anySatisfy(text ->
            assertThat(text).contains("markTerminal").contains("0 行"));
    }

    /**
     * Ruling 45④：{@code markTerminal} <b>抛出</b>与<b>返回 0 行</b>是两件事，日志不许共用一句。
     * 前者是"数据库根本没执行这条语句"（连接断了、锁等待超时），后者才是"被回收器或并发的另一方
     * 改走了"。旧写法抛出时也把 {@code settled} 记成 0，于是每一次连接级故障都被诊断成竞争，
     * 而运维看见"影响 0 行"就不会再去查数据库连通性。
     */
    @Test
    void 建沙盒失败而markTerminal抛出时不说成影响0行() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(mapper.markTerminal(any(), anyString(), anyString()))
            .thenThrow(new DataAccessResourceFailureException("cue_sandbox 连不上"));
        gateway.failCreate = new SandboxUnavailableException(SandboxFailureException.Reason.POD_API_FAILURE,
            "/pods", 403, "创建 Pod 失败：pods is forbidden");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(SandboxUnavailableException.class);

        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("没能打上 FAILED").contains("uk_agent_active"));
        assertThat(loggedMessages()).allSatisfy(text ->
            assertThat(text).as("语句抛出时不许说成'影响 0 行'——那是竞争，不是连接故障").doesNotContain("影响 0 行"));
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

    /**
     * Ruling 34 那一半（Error 也必须收尾再原样抛出去）没变，Ruling 41 这一半变了：
     * 从 {@code createPod} 里炸出来的 Error <b>不是</b>一个 SandboxFailureException，
     * 于是"没有 Pod"这件事根本证明不了（{@code NoClassDefFoundError} 完全可能发生在响应
     * 反序列化那一侧，而 Pod 已经建出来了）——按情形 3 留 RELEASING，交对账按 pod_name 收。
     */
    @Test
    void 网关里炸出Error也要收尾并原样抛出() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreateError = new NoClassDefFoundError("sandbox agent 依赖不在镜像里");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(NoClassDefFoundError.class);

        // 与 Task 9 的 AgentRunner 同一口径：Error 也必须把行收掉再抛出去，
        // 否则 uk_agent_active 会被一条 STARTING 行永久卡住，而栈里看不见这件事
        verify(mapper).transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RELEASING),
            contains("依赖不在镜像里"));
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(gateway.deleted).singleElement()
            .satisfies(handle -> assertThat(handle.podName()).isEqualTo(harness.insertedPodNames.get(0)));
        assertNoNonTerminalRowBehind(mapper, true);
    }

    /**
     * Ruling 45③：RELEASING 那一跳的 {@code catch (RuntimeException)} 以前<b>一条测试都没有</b>——
     * 把它删掉，全套照绿，而 {@code acquire} 从此裸抛 {@code DataAccessException}，
     * 正好破掉 M6 刚写进类注释的那条契约（对外只有"交出 RUNNING"与沙箱级两种结局）。
     */
    @Test
    void 结果未知收尾时transition抛出也只归沙箱级() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreate = new IllegalStateException("Socket timeout while creating the pod");
        when(mapper.transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RELEASING), anyString()))
            .thenThrow(new DataAccessResourceFailureException("cue_sandbox 连不上"));

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("Socket timeout");     // 数据库异常不许顶掉原始失败原因

        // 账本写不进去不等于什么都不做：按 pod_name 的尽力删除照做，行留给回收器按 expires_at 收
        assertThat(gateway.deleted).singleElement()
            .satisfies(handle -> assertThat(handle.podName()).isEqualTo(harness.insertedPodNames.get(0)));
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("没能转成 RELEASING").contains("兜底回收"));
    }

    /**
     * Ruling 45②：尽力删除那一步只 catch {@code RuntimeException} 是不够的。
     * 同一个 {@code NoClassDefFoundError} 完全可能在删除那一侧再来一次，从 {@code settleReleasing}
     * 里第二次抛出来就会把 {@code start()} 承诺"原样抛出"的那个<b>原始</b> Error 顶掉——
     * 运维拿到的栈指向删除，而真正坏掉的是创建那一步（口径同 Ruling 34）。
     */
    @Test
    void 结果未知收尾时删除再炸出Error也不许顶掉原始Error() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreateError = new NoClassDefFoundError("原始 Error：agent 依赖不在镜像里");
        gateway.failDeleteError = new AssertionError("第二个 Error：删除时又炸");

        Throwable thrown = catchThrowable(() -> lifecycle.acquire(3L, 1L, 7L));

        assertThat(thrown).isInstanceOf(NoClassDefFoundError.class)
            .hasMessage("原始 Error：agent 依赖不在镜像里");
        // 收口照做：行转成 RELEASING 留给对账；第二次 Error 既不顶掉原始 Error，也不许伪装成"没事"
        verify(mapper).transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RELEASING), anyString());
        assertNoNonTerminalRowBehind(mapper, true);
    }

    /**
     * Ruling 56（Ruling 55 没落地的那一条）：{@code settleFailed} 里 {@code markTerminal} 那道守卫
     * 仍只接 {@code RuntimeException}，而它<b>不在任何清单上</b>——本类注释已经把"收尾路径上没有任何
     * 一次调用被允许换掉调用方正在抛的那个异常"写成全类规则，这一处却还在规则外面。
     * 缺的那一半是真形态：MyBatis 的语句完全可能在<b>类加载</b>上炸（驱动/插件缺类、
     * {@code ExceptionInInitializerError}，本计划已在 Task 12/13 见过），而从 {@code start()} 的
     * {@code catch (RuntimeException)} 块里再炸出一个 Error 是<b>不会</b>被同一个 try 的
     * {@code catch (Error)} 接住的——它直接把 {@code acquire} 对外唯一的异常类型换了个没人接的。
     */
    @Test
    void FAILED收尾打终态炸出Error时也不许顶掉原始失败() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failReady = new SandboxUnavailableException(SandboxFailureException.Reason.HEALTHZ_NOT_READY,
            "Pod ready 但 /healthz 不达标；日志尾部=ModuleNotFoundError");
        when(mapper.markTerminal(any(), eq(SandboxStates.FAILED), anyString()))
            .thenThrow(new ExceptionInInitializerError("第二个 Error：打终态时类初始化又失败"));

        Throwable thrown = catchThrowable(() -> lifecycle.acquire(3L, 1L, 7L));

        assertThat(thrown).as("调用方拿到的还是沙箱级那一句、里面带着原始失败，不是打终态侧那个 Error")
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("ModuleNotFoundError");
        // guard 接住 Error 不等于收口成功：那一行还留在非终态里，只有下一轮/回收器能救，日志必须说清
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("没能打上 FAILED").contains("uk_agent_active"));
        assertThat(gateway.deleted).as("打终态炸了不等于不再尽力删半成品")
            .singleElement().satisfies(handle -> assertThat(handle.podName())
                .isEqualTo(harness.insertedPodNames.get(0)));
    }

    /**
     * Ruling 51（同一个洞的第二处）：{@link #结果未知收尾时删除再炸出Error也不许顶掉原始Error} 补的是
     * {@code settleReleasing} 里那次删除，而 <b>{@code settleFailed} 里删半成品那一步</b>只接
     * {@code RuntimeException}。这一档的原始异常是 {@code waitReady} 那一条（Pod 确实存在、按 §6 打 FAILED），
     * 删除侧的 {@code ExceptionInInitializerError} 一旦逃出去，运维拿到的栈就指向删除，
     * 而真正坏掉的是等就绪那一段；口径同 Ruling 34/45②：收尾路径上没有任何一次调用被允许
     * 换掉调用方要抛的那个异常。
     */
    @Test
    void FAILED收尾时删半成品炸出Error也不许顶掉原始失败() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failReady = new SandboxUnavailableException(SandboxFailureException.Reason.HEALTHZ_NOT_READY,
            "Pod ready 但 /healthz 不达标；日志尾部=ModuleNotFoundError");
        gateway.failDeleteError = new ExceptionInInitializerError("第二个 Error：删半成品时类初始化又失败");

        Throwable thrown = catchThrowable(() -> lifecycle.acquire(3L, 1L, 7L));

        assertThat(thrown).as("原始失败必须原样出去，不是删除侧那个 Error")
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("healthz");
        // 删除炸了不等于没收口：行照打 FAILED，额度照还
        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), contains("ModuleNotFoundError"));
        assertNoNonTerminalRowBehind(mapper);
    }

    /**
     * Ruling 51（同一个洞的第三处）：{@code settleReleasing} 里"RELEASING 那一跳"自己那条
     * {@code transition} 的 guard 也只接 {@code RuntimeException}。
     * {@link #结果未知收尾时transition抛出也只归沙箱级()} 演的是数据库异常那一档（Ruling 45③），
     * 而 MyBatis 的语句完全可能在<b>类加载</b>上炸（驱动/插件缺类），那一档是 {@code Error}：
     * 让它逃出去就顶掉了 {@code start()} 承诺原样抛出的原始失败，还顺手把对外契约换成一个没人接的类型。
     */
    @Test
    void RELEASING那一跳炸出Error时也不许顶掉原始失败() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        gateway.failCreate = new IllegalStateException("Socket timeout while creating the pod");
        when(mapper.transition(any(), eq(SandboxStates.STARTING), eq(SandboxStates.RELEASING), anyString()))
            .thenThrow(new ExceptionInInitializerError("第二个 Error：那一跳自己炸"));

        Throwable thrown = catchThrowable(() -> lifecycle.acquire(3L, 1L, 7L));

        assertThat(thrown).as("调用方拿到的还是沙箱级那一句，里面带着原始失败")
            .isInstanceOf(SandboxUnavailableException.class)
            .hasMessageContaining("Socket timeout");
        // guard 接住 Error 不等于什么都不做：按 pod_name 的尽力删除照做，行留给回收器
        assertThat(gateway.deleted).singleElement()
            .satisfies(handle -> assertThat(handle.podName()).isEqualTo(harness.insertedPodNames.get(0)));
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("没能转成 RELEASING").contains("兜底回收"));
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

    /**
     * Ruling 51（同一个洞的第一处）：{@code release()} 里那次删除只接 {@code RuntimeException}，
     * 而 Ruling 40 给这个方法定的契约是"<b>四条写一个都不许外抛</b>"——只接 {@code RuntimeException}
     * 时那条契约缺了 {@code Error} 那一半。这里把调用方真实的使用形状演出来：{@code release()} 跑在
     * 调用方的 {@code finally} 里，删除自己抛出 {@code NoClassDefFoundError}（缺类、
     * {@code ExceptionInInitializerError} 是本计划已经见过的真实形态）时，逃出去的仍然必须是
     * 调用方<b>原来那一个</b>异常对象，而不是清理动作换上的那一个（口径同 Ruling 34/45②）。
     */
    @Test
    void release里删Pod炸出Error时不许顶掉调用方finally里正要抛的那个异常() {
        gateway.failDeleteError = new NoClassDefFoundError("第二个 Error：删除时 fabric8 的依赖不在类路径里");
        Sandbox sandbox = existing(SandboxStates.RUNNING);
        IllegalStateException original = new IllegalStateException("任务失败的真实原因");

        Throwable thrown = catchThrowable(() -> {
            try {
                throw original;
            }
            finally {
                lifecycle.release(sandbox, "任务结束");
            }
        });

        assertThat(thrown).as("收尾路径上没有任何一次调用被允许换掉调用方要抛的那个异常").isSameAs(original);
        // 删除炸了不等于不收口：终态那条写照做，额度还回去
        verify(mapper).markTerminal(5L, SandboxStates.RELEASED, "任务结束");
        assertThat(sandbox.getState()).isEqualTo(SandboxStates.RELEASED);
    }

    /**
     * Ruling 40 的第二个抛出点：{@code transition} 自己抛（库里那一行了不了、连接断了）。
     * 方法自己的注释说了"四条写一个都不许外抛"，而 {@code settleFailed} 早就把同一句包住了 —
     * 删掉那层 guard 的话这里红：异常会从调用方的 {@code finally} 里逃出去顶掉真正的原因。
     */
    @Test
    void release里transition抛出的数据库异常不许从finally里抛出去() {
        when(mapper.transition(any(), anyString(), anyString(), anyString()))
            .thenThrow(new DataAccessResourceFailureException("cue_sandbox 连不上"));
        Sandbox sandbox = existing(SandboxStates.RUNNING);

        assertThatCode(() -> lifecycle.release(sandbox, "任务结束")).doesNotThrowAnyException();

        // 账本写不进去不等于"那就不必停了"：删 Pod 与打终态两步照做，Pod 才是真正吃节点的东西
        assertThat(gateway.calls).contains("delete");
        verify(mapper).markTerminal(5L, SandboxStates.RELEASED, "任务结束");
    }

    /**
     * Ruling 40 的第三个抛出点：{@code markTerminal} 自己抛。
     * 这一档比 {@code transition} 那一档严重：库里那一行还留在非终态里占住 {@code uk_agent_active}，
     * 只有回收器能放它走，所以日志得是 ERROR 并说出这一点；而内存里那份<b>不许</b>改成 RELEASED（M4）。
     */
    @Test
    void release里markTerminal抛出的数据库异常也不许从finally里抛出去() {
        when(mapper.markTerminal(any(), anyString(), anyString()))
            .thenThrow(new DataAccessResourceFailureException("cue_sandbox 连不上"));
        Sandbox sandbox = existing(SandboxStates.RUNNING);

        assertThatCode(() -> lifecycle.release(sandbox, "任务结束")).doesNotThrowAnyException();

        assertThat(gateway.calls).contains("delete");
        assertThat(sandbox.getState()).as("库里那一行还是非终态，内存里不许说成已释放")
            .isEqualTo(SandboxStates.RELEASING);
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("没能打上 RELEASED").contains("uk_agent_active"));
    }

    /**
     * Ruling 56（Ruling 55 欠的那两条，第一条）：{@code release()} 里 {@code transition} 那道守卫仍只接
     * {@code RuntimeException}。{@link #release里transition抛出的数据库异常不许从finally里抛出去()}
     * 演的是 Spring 那一档，而 Ruling 40 说的"四条写一个都不许外抛"缺的是 {@code Error} 那一半：
     * MyBatis 语句自己炸在类加载上（缺类、{@code ExceptionInInitializerError}）时，它从调用方的
     * {@code finally} 里逃出去，换掉的正是调用方要报的那个原始异常。
     */
    @Test
    void release里transition守卫炸出Error时不许顶掉调用方finally里那个异常() {
        when(mapper.transition(any(), anyString(), anyString(), anyString()))
            .thenThrow(new ExceptionInInitializerError("第二个 Error：那一跳自己炸缺类"));
        Sandbox sandbox = existing(SandboxStates.RUNNING);
        IllegalStateException original = new IllegalStateException("任务失败的真实原因");

        Throwable thrown = catchThrowable(() -> {
            try {
                throw original;
            }
            finally {
                lifecycle.release(sandbox, "任务结束");
            }
        });

        assertThat(thrown).as("收尾路径上没有任何一次调用被允许换掉调用方要抛的那个异常").isSameAs(original);
        // 接住 Error 不等于就地停下：没打上 RELEASING 也照样删 Pod、照样打终态（口径同 Ruling 51 那三处）
        assertThat(gateway.calls).contains("delete");
        verify(mapper).markTerminal(5L, SandboxStates.RELEASED, "任务结束");
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text).contains("没能转成 RELEASING"));
    }

    /**
     * Ruling 56（Ruling 55 欠的那两条，第二条）：{@code release()} 里 {@code markTerminal} 那道守卫同理。
     * 这一档比 {@code transition} 那一档更糟——库里那一行还留在非终态里占住 {@code uk_agent_active}，
     * 而此刻 {@code release()} 是调用方 {@code finally} 里最后一步：让 Error 逃出去，运维拿到的栈指向缺类，
     * 真正坏掉的那一次任务失败被整个替掉，而这个 Agent 还要被卡到兜底回收为止。
     */
    @Test
    void release里markTerminal守卫炸出Error时不许顶掉调用方finally里那个异常() {
        when(mapper.markTerminal(any(), anyString(), anyString()))
            .thenThrow(new NoClassDefFoundError("第二个 Error：打终态时缺类"));
        Sandbox sandbox = existing(SandboxStates.RUNNING);
        IllegalStateException original = new IllegalStateException("任务失败的真实原因");

        Throwable thrown = catchThrowable(() -> {
            try {
                throw original;
            }
            finally {
                lifecycle.release(sandbox, "任务结束");
            }
        });

        assertThat(thrown).as("四条写一个都不许外抛，缺的就是这一半").isSameAs(original);
        assertThat(sandbox.getState()).as("终态没落库，内存里不许说成 RELEASED")
            .isEqualTo(SandboxStates.RELEASING);
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("没能打上 RELEASED").contains("uk_agent_active"));
    }

    /**
     * 复核 M4：{@code markTerminal} 返回 0 是"这行已经不归我管"（类注释自己写的读法）。
     * 这时候把内存改成 RELEASED 就是在对拿着这一行的人说谎——Task 15 会跨调用持有这个对象，
     * 而 {@code requireRunning} 读的正是内存里的状态。
     */
    @Test
    void release的markTerminal返回0时不把内存状态说成已释放() {
        when(mapper.markTerminal(any(), anyString(), anyString())).thenReturn(0);
        Sandbox sandbox = existing(SandboxStates.RUNNING);

        lifecycle.release(sandbox, "任务结束");

        assertThat(sandbox.getState()).isEqualTo(SandboxStates.RELEASING);
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text).contains("0 行"));
    }

    /**
     * Ruling 45①：两条写<b>都</b>输竞争时内存里也不许留 RUNNING。
     * {@code transition} 落 0 行（没打上 RELEASING）、{@code markTerminal} 也落 0 行（那一行已被
     * 并发的另一方打成终态），而 Pod 已经删了——此时内存说 RUNNING，Task 15 就会拿着这个对象
     * 继续 exec，一路撞进网关换回一个 404；说成 RELEASING 才由 {@code requireRunning} 在生命周期层挡下。
     * 修法只有这一行赋值，<b>不</b>回读整行（那多出来的一次查询只在竞争里出现，不值）。
     */
    @Test
    void release两条写都输竞争时内存停在RELEASING而不是RUNNING() {
        when(mapper.transition(any(), anyString(), anyString(), anyString())).thenReturn(0);
        when(mapper.markTerminal(any(), anyString(), anyString())).thenReturn(0);
        Sandbox sandbox = existing(SandboxStates.RUNNING);

        lifecycle.release(sandbox, "任务结束");

        assertThat(gateway.calls).as("两条写都输了，删除照做（Pod 才是真正吃节点的东西）").contains("delete");
        assertThat(sandbox.getState())
            .as("那一行已终态而 Pod 已删：说成 RUNNING 等于让调用方去撞网关的 404")
            .isEqualTo(SandboxStates.RELEASING);
        assertThatThrownBy(() -> lifecycle.exec(sandbox, "echo 1", null))
            .as("requireRunning 必须挡在生命周期层，而不是把命令发到没有 Pod 的地方")
            .isInstanceOf(SandboxUnavailableException.class);
    }

    /**
     * 复核 M2：{@code stop_reason} 的截断必须<b>留尾</b>而不是留头。
     * 网关那两条失败消息把 {@code ；日志尾部=} 放在最后（{@code Fabric8SandboxGateway.waitReady}），
     * 整句可以到 ~900 字符（{@code summary()} ≤300 + 尾部 ≤400），而列是 VARCHAR(512)——
     * 按头截断时恰好把 spec §6 点名要的那段日志切掉，留下的全是"没用的前半句"。
     */
    @Test
    void 建沙盒失败的截断保住的是日志尾部而不是头部() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        String noise = "拉取镜像中 layer sha256:aaaa 已完成 ".repeat(60);
        gateway.failReady = new SandboxUnavailableException(SandboxFailureException.Reason.HEALTHZ_NOT_READY,
            "Pod ready 但 /healthz 不达标（" + noise + "15 秒的窗口已用完）；日志尾部=OOMKilled agent 退出码 137");

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L)).isInstanceOf(SandboxUnavailableException.class);

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(any(), eq(SandboxStates.FAILED), reason.capture());
        String stored = reason.getValue();
        assertThat(stored).hasSizeLessThanOrEqualTo(500)
            .startsWith("建沙盒失败：")                     // 固定前缀是这句话的身份，不能跟着一起被切
            .endsWith("日志尾部=OOMKilled agent 退出码 137");   // 尾部才是运维要看的那一段
    }

    /** 复核 M5：ready 之后那一段余量是网关的两个常量之和，抄成字面量就会随网关漂移。 */
    @Test
    void 就绪余量是从网关那两个常量推出来的() {
        assertThat(SandboxLifecycle.startingBudgetSeconds(properties))
            .isEqualTo(properties.getPodReadyTimeoutSeconds()
                + Fabric8SandboxGateway.HEALTHZ_WINDOW_SECONDS + Fabric8SandboxGateway.HEALTHZ_WAIT_SECONDS);
    }

    /**
     * 复核 M6：{@code acquire} 对外说的是"交出 RUNNING 或抛 {@code SandboxUnavailableException}"，
     * 而 {@code insert} 那一趟除了唯一键撞车还会别的（连接断了、列太长）。
     * 裸的 {@code DataAccessException} 逃出去等于让工具面（Task 15）接不住——它只 catch 沙箱失败那一族。
     */
    @Test
    void 占位插入撞上非唯一键的数据库故障时也归到沙箱级() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(null);
        when(mapper.insert(any(Sandbox.class))).thenThrow(new DataAccessResourceFailureException("库断了"));

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasCauseInstanceOf(DataAccessException.class);

        // 那一行根本没插进去：不许 markTerminal（把它当成我们收掉的行是假账），也不许建 Pod
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(gateway.calls).isEmpty();
    }

    /** 同一档的另一半：复用路径上 {@code task_id} 写不进去也是沙箱级，不是裸的 MyBatis 异常。 */
    @Test
    void 复用路径上task_id写不进去时归到沙箱级而不是让数据库异常逃出去() {
        when(mapper.selectActiveByAgent(3L)).thenReturn(existing(SandboxStates.RUNNING));
        when(mapper.updateById(any(Sandbox.class))).thenThrow(new DataAccessResourceFailureException("库断了"));

        assertThatThrownBy(() -> lifecycle.acquire(3L, 1L, 7L))
            .isInstanceOf(SandboxUnavailableException.class)
            .hasCauseInstanceOf(DataAccessException.class);

        // 行本身好好的（RUNNING、归这个 Agent），只是 task_id 没写上——不许顺手把它判死
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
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
        // 只断言"是指令级"就够了：这一族两个子类互斥，再补一条 isNotInstanceOf(SandboxUnavailableException)
        // 永远为真（复核 M8 / Ruling 32 的口径），所以这里不写那种挡不住任何东西的断言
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

    /**
     * 一条退出 + 它允不允许"留下 RELEASING"。
     *
     * <p>{@code unknownOutcome} 就是 Ruling 41 的那把尺子：这一次调用能不能证明集群里没有 Pod 对象。
     * 能（客户端没建起来 / API Server 明确回 4xx）→ 只许打终态；
     * 不能（没有状态码、5xx、连接级、压根不是 SandboxFailureException 的东西，含 Error）→ 必须留 RELEASING，
     * 而这时候"打上终态"反而是错的（会把可能还活着的容器从账上摘掉）。
     *
     * @param name           这条出口叫什么（失败信息里就是它）
     * @param perturb        怎么把这一轮弄失败
     * @param unknownOutcome 是不是"建 Pod 结果未知"那一档
     */
    private record Exit(String name, Consumer<Harness> perturb, boolean unknownOutcome) {
    }

    /**
     * 判据从"每条非 RUNNING 退出都打上终态"改成 Ruling 41 的两档：<b>终态，或（且只在情形 3）RELEASING</b>。
     * 之所以要改：FAILED 是终态，会把这一行从 {@code sumActiveUsage} 里摘掉，
     * 而"建 Pod 结果未知"那一刻容器可能真的还在节点上跑——账上看不见的容器才是 spec §3.3
     * 要用 RELEASING + 对账堵的那个洞。留下来的 RELEASING 行仍计容量、且 {@code reuse} 拒绝交出，
     * 所以那个 Agent 要等回收器（Task 14）收掉才能拿到新沙盒：这是 §3.3 明确接受的窗口。
     */
    @Test
    void acquire的每一条非RUNNING退出要么打上终态要么留RELEASING() {
        List<Exit> exits = List.of(
            new Exit("镜像架构不合", h -> when(h.checker.check(anyString()))
                .thenReturn(new ImageManifestChecker.Result(false, "ARCH_MISSING: 缺 linux/arm64")), false),
            new Exit("集群挑不出", h -> when(h.clusterPool.pick(any(SandboxProfile.class)))
                .thenThrow(ClusterExhaustedException.withoutEligibleCluster(List.of("orbstack 没启用"))), false),
            new Exit("建Pod被明确拒4xx", h -> h.gateway.failCreate = new SandboxUnavailableException(
                SandboxFailureException.Reason.POD_API_FAILURE, "/pods", 422, "资源不够"), false),
            new Exit("建Pod时客户端没建起来", h -> h.gateway.failCreate = new SandboxUnavailableException(
                SandboxFailureException.Reason.CLIENT_UNAVAILABLE, "客户端建不起来"), false),
            new Exit("建Pod结果未知(无状态码)", h -> h.gateway.failCreate = new IllegalStateException("Socket timeout"),
                true),
            new Exit("建Pod结果未知(5xx)", h -> h.gateway.failCreate = new SandboxUnavailableException(
                SandboxFailureException.Reason.API_SERVER_STATUS, "/pods", 503, "etcd 不可用"), true),
            new Exit("网关炸出Error", h -> h.gateway.failCreateError = new NoClassDefFoundError("依赖不在镜像里"),
                true),
            new Exit("等就绪失败(Pod 确实存在)", h -> h.gateway.failReady =
                new SandboxUnavailableException(SandboxFailureException.Reason.POD_NOT_READY, "等待就绪失败"), false),
            new Exit("转STARTING被抢走", h -> when(h.mapper.transition(any(), eq(SandboxStates.RESERVED),
                eq(SandboxStates.STARTING), anyString())).thenReturn(0), false),
            new Exit("转RUNNING被抢走", h -> when(h.mapper.transition(any(), eq(SandboxStates.STARTING),
                eq(SandboxStates.RUNNING), anyString())).thenReturn(0), false),
            new Exit("建好之后顺延没落到行上", h -> when(h.mapper.renewExpiresAt(any(), any(LocalDateTime.class)))
                .thenReturn(0), false));

        for (Exit exit : exits) {
            Harness h = new Harness();
            when(h.mapper.selectActiveByAgent(3L)).thenReturn(null);
            exit.perturb().accept(h);

            Throwable thrown = catchThrowable(() -> h.lifecycle.acquire(3L, 1L, 7L));
            assertThat(thrown).as(exit.name() + "：要么交出 RUNNING，要么抛沙箱级失败").isNotNull();
            assertNoNonTerminalRowBehind(h.mapper, exit.unknownOutcome());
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
