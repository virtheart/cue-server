package com.virtheart.palink.core.sandbox;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.virtheart.palink.core.k8s.K8sClusterReader;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.SandboxMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 回收器是唯一防线：Agent 线程崩了不会走 finally（spec §3.3）。它收四类：
 * 过期（expires_at 已过）、卡住（RESERVED/STARTING 超过<b>两份</b>建沙盒的耐心，Ruling 48）、
 * 丢失（账上活着而集群里没了）、
 * <b>正在停</b>（RELEASING 行——下一轮就收，不看 {@code expires_at}，Ruling 41）。
 *
 * <p>要钉的是"标 LOST 之前先删 Pod"和"删不掉也要标 LOST"：
 * 前者不留孤儿容器，后者不出现"账上永远非终态"的行——那会把这个 Agent 的 1:1 额度永久占住。
 *
 * <p>RELEASING 那一类有两个专属要求：终态是 <b>RELEASED</b>（这一档是"停"而不是"建失败"），
 * 且 {@code stop_reason} 要留住原来那句（Task 13 已经把"建沙盒失败：…日志尾部=…"或调用方的停止原因
 * 写进去了），回收器只<b>往后追加</b>自己的那句话。
 *
 * <p>还有三条是这一层最容易写错的：单行失败不许中断整轮扫描（一个集群读不到不能把别的 Agent 也拖住），
 * 以及<b>读不到集群时不许判丢失</b>（那会把好好跑着的沙盒收成 LOST——误杀一侧的错）。
 * 第三条由 Ruling 57 补上：<b>删除之前按 id 重读这一行</b>——扫描交出的那份是旧快照，一行在扫描与删除
 * 之间被顺延或被改走了状态时，这一轮整个不碰它（既不删容器也不写终态），宁可多等一轮也不写出假 LOST。
 *
 * <p>桩的形状：{@link Recorder} 把"回收器只该做的两件事"（删 Pod、问在不在）录下来，
 * 其余网关方法一律桩成当场炸——取日志、建 Pod 都不是这一层的活儿（同 SandboxLifecycleTest 的 M11 口径）。
 */
class SandboxReaperTest {

    /**
     * 默认配置下一次建立的最坏墙上时间：120 秒 {@code waitReady} + 15 秒 {@code /healthz} 收敛窗口
     * + 5 秒那一轮在途请求（{@code SandboxLifecycle.startingBudgetSeconds}）。
     * 写在这里是为了让"阈值是它的两倍"这一条有着力点，不在实现里抄数字。
     */
    private static final long DEFAULT_STARTING_BUDGET = 140L;

    /** Ruling 48：卡死阈值 = 2 × 预算；多出来的那一份是 {@code createPod} 自己的墙上时间（预算不含）。 */
    private static final long DEFAULT_STUCK_THRESHOLD = 2 * DEFAULT_STARTING_BUDGET;

    /** 失败路径本来就要打 warn/error；把这一层的日志收进内存而不是刷进裸跑输出（同 SandboxLifecycleTest）。 */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    /**
     * "账本里此刻有什么"（Ruling 57 的桩）：回收器删 Pod 之前会按 id 重读这一行，而 Mockito 对没桩过的
     * 对象方法返回 null——那会被读成"行已经没了"，于是每条正常路径都变成"跳过本轮"。
     * {@link #scanned} 把扫描交出去的那些行登记进来，重读就原样还回同一行（= 没人动过它）。
     */
    private final List<Sandbox> ledger = new ArrayList<>();

    private SandboxMapper mapper;

    private Recorder gateway;

    private K8sClusterReader clusterReader;

    private SandboxProperties properties;

    private SandboxReaper reaper;

    /** 回收器该碰的只有 deletePod 与 podGone；其余一律当场炸。 */
    private static final class Recorder implements SandboxGateway {

        final List<String> calls = new ArrayList<>();

        /** {@code podGone} 的答复；默认 false = "集群里还在"，判丢失那一类自己改成 true。 */
        boolean gone;

        RuntimeException failDelete;

        /** 删除那一步炸出 Error（NoClassDefFoundError 之类）时这一行仍须收成终态。 */
        Error failDeleteError;

        /** 非 null 时只让这个集群码炸，别的集群照常——"单行失败不中断整轮"就这么演。 */
        String failClusterFor;

        @Override
        public SandboxHandle createPod(K8sCluster cluster, Sandbox sandbox) {
            throw new AssertionError("回收器不许建 Pod");
        }

        @Override
        public void waitReady(K8sCluster cluster, SandboxHandle handle, long timeoutSeconds) {
            throw new AssertionError("回收器不许等就绪");
        }

        @Override
        public void deletePod(K8sCluster cluster, SandboxHandle handle) {
            if (failClusterFor != null && failClusterFor.equals(cluster.getConnCode())) {
                throw new IllegalStateException("集群 " + cluster.getConnCode() + " 不可达");
            }
            calls.add("delete:" + handle.podName());
            if (failDeleteError != null) {
                throw failDeleteError;
            }
            if (failDelete != null) {
                throw failDelete;
            }
        }

        @Override
        public boolean podGone(K8sCluster cluster, SandboxHandle handle) {
            if (failClusterFor != null && failClusterFor.equals(cluster.getConnCode())) {
                throw new IllegalStateException("集群 " + cluster.getConnCode() + " 不可达");
            }
            calls.add("gone:" + handle.podName());
            return gone;
        }

        /** 日志尾部是网关（Task 12）与生命周期（Task 13）的活儿，回收器一次都不该调。 */
        @Override
        public String tailLogs(K8sCluster cluster, SandboxHandle handle, int lines) {
            throw new AssertionError("回收器不该取日志尾部：要写的结论由行里那句 stop_reason 提供");
        }

        @Override
        public ExecResult exec(K8sCluster cluster, SandboxHandle handle, String cmd, long timeoutSeconds) {
            throw new AssertionError("回收器不许执行命令");
        }

        @Override
        public FileContent readFile(K8sCluster cluster, SandboxHandle handle, String path) {
            throw new AssertionError("回收器不许读文件");
        }

        @Override
        public void writeFile(K8sCluster cluster, SandboxHandle handle, String path, String content) {
            throw new AssertionError("回收器不许写文件");
        }

        @Override
        public FileListing listFiles(K8sCluster cluster, SandboxHandle handle, String path) {
            throw new AssertionError("回收器不许列目录");
        }
    }

    @BeforeEach
    void setUp() {
        logs.start();
        Logger logger = (Logger) LoggerFactory.getLogger(SandboxReaper.class);
        logger.addAppender(logs);
        logger.setAdditive(false);     // 失败路径的 warn/error 只进内存列表，不刷进裸跑输出
        mapper = mock(SandboxMapper.class);
        gateway = new Recorder();
        clusterReader = mock(K8sClusterReader.class);
        K8sCluster cluster = new K8sCluster();
        cluster.setConnCode("orbstack");
        when(clusterReader.require(anyString())).thenReturn(cluster);
        properties = new SandboxProperties();
        reaper = new SandboxReaper(mapper, gateway, clusterReader, properties);
        // 四类扫描默认都空转：每条测试只管自己那一类，别互相污染
        when(mapper.selectReleasing()).thenReturn(List.of());
        when(mapper.selectExpired()).thenReturn(List.of());
        when(mapper.selectStuck(anyLong())).thenReturn(List.of());
        when(mapper.selectActiveRunning()).thenReturn(List.of());
        // markTerminal 是返回影响行数的守卫式更新，而 Mockito 对没桩过的 int 方法返回 0——
        // 实现会把 0 读成"这一行已被并发的另一方收掉"，于是每条正常路径都变成异常路径（同 SandboxLifecycleTest）。
        // 要演"抢输了"的测试在自己那条里覆写回 0。
        when(mapper.markTerminal(any(), anyString(), anyString())).thenReturn(1);
        // Ruling 57：删除之前按 id 重读。默认把扫描交出去的那一行原样还回去（= 没人动过它），
        // 要演"扫描与写之间被改走"的测试在自己那条里覆写 selectById。
        when(mapper.selectById(any())).thenAnswer(invocation -> ledger.stream()
            .filter(sandbox -> Objects.equals(sandbox.getId(), invocation.getArgument(0, Long.class)))
            .findFirst().orElse(null));
    }

    @AfterEach
    void detachAppender() {
        Logger logger = (Logger) LoggerFactory.getLogger(SandboxReaper.class);
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    /** 这一轮打出来的日志正文（"本轮不收"那一档只能从日志问）。 */
    private List<String> loggedMessages() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static Sandbox row(String state, LocalDateTime expiresAt, long createdSecondsAgo) {
        return row(state, expiresAt, createdSecondsAgo, "");
    }

    private static Sandbox row(String state, LocalDateTime expiresAt, long createdSecondsAgo, String stopReason) {
        Sandbox sandbox = new Sandbox();
        sandbox.setId(5L);
        sandbox.setAgentId(3L);
        sandbox.setConnCode("orbstack");
        sandbox.setNamespace("palink-sandbox");
        sandbox.setPodName("sbx-a3-s5");
        sandbox.setPodUid("uid-5");
        sandbox.setState(state);
        sandbox.setStopReason(stopReason);
        sandbox.setExpiresAt(expiresAt);
        sandbox.setCreateTime(LocalDateTime.now().minusSeconds(createdSecondsAgo));
        return sandbox;
    }

    /**
     * 把扫描交出去的那些行登记进 {@link #ledger}，让 Ruling 57 那次重读问得到东西
     * （默认还回<b>同一行</b> = "扫描之后没人动过它"，正是正常路径要的答复）。
     *
     * @param rows 这一类扫描的行
     * @return 同一个列表，直接交给扫描的桩
     */
    private List<Sandbox> scanned(Sandbox... rows) {
        ledger.addAll(List.of(rows));
        return List.of(rows);
    }

    /**
     * 重读时还回来的那一行"当下的样子"（Ruling 57）：只换 {@code state} 与 {@code expires_at}
     * 这两列——正是 qualify 它进这一类扫描的那两列，其余字段照抄，好让断言只可能因为这两列而红。
     *
     * @param snapshot  扫描那一刻交给回收器的那一行
     * @param state     现在的状态
     * @param expiresAt 现在的回收时刻
     * @return 另一份行
     */
    private static Sandbox rereadAs(Sandbox snapshot, String state, LocalDateTime expiresAt) {
        Sandbox current = new Sandbox();
        current.setId(snapshot.getId());
        current.setAgentId(snapshot.getAgentId());
        current.setConnCode(snapshot.getConnCode());
        current.setNamespace(snapshot.getNamespace());
        current.setPodName(snapshot.getPodName());
        current.setPodUid(snapshot.getPodUid());
        current.setStopReason(snapshot.getStopReason());
        current.setCreateTime(snapshot.getCreateTime());
        current.setState(state);
        current.setExpiresAt(expiresAt);
        return current;
    }

    @Test
    void 过期的一律收掉并标LOST() {
        when(mapper.selectExpired()).thenReturn(scanned(row(SandboxStates.RUNNING,
            LocalDateTime.now().minusMinutes(1), 600)));

        reaper.sweep();

        assertThat(gateway.calls).contains("delete:sbx-a3-s5");
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.LOST), contains("超时未回收"));
    }

    @Test
    void 还没过期且集群里还在的不动() {
        gateway.gone = false;      // 集群里还在
        when(mapper.selectActiveRunning()).thenReturn(scanned(
            row(SandboxStates.RUNNING, LocalDateTime.now().plusMinutes(20), 60)));

        reaper.sweep();

        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
    }

    /**
     * 账上 RUNNING 而集群里没了 → LOST，且<b>那句结论必须带上 {@code pod_uid}</b>：
     * spec §6 说的就是"按 {@code pod_uid} 对账"，而 Ruling 46 的三条判据里有两条（同名换对象、
     * phase 已终态）光看行是问不出来的——日志与 stop_reason 里没有这个数，运维就没法把"回收器说我那
     * 一个没了"和集群里留下的那个同名对象对上号，这条 LOST 也就成了不可核对的一句话。
     */
    @Test
    void 账上RUNNING但集群里已经没了的标LOST() {
        gateway.gone = true;       // podGone 返回 true 才是"没了"
        when(mapper.selectActiveRunning()).thenReturn(scanned(
            row(SandboxStates.RUNNING, LocalDateTime.now().plusMinutes(20), 60)));

        reaper.sweep();

        assertThat(gateway.calls).contains("gone:sbx-a3-s5");
        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.LOST), reason.capture());
        assertThat(reason.getValue())
            .contains("不在集群里")
            .as("对账的结论要能回指到集群里那一个对象")
            .contains("pod_uid=uid-5");
    }

    /**
     * 卡住那一类收的是<b>超过两份建沙盒预算</b>的行（Ruling 48，默认 280 秒），不是 1 × 预算：
     * 预算只覆盖 {@code waitReady}，而阈值比的是 {@code create_time}（占位那一刻起的墙上时间），
     * {@code createPod} 自己的往返不在预算里。原因那句要把阈值秒数说清——运维按它判"回收器多久会出手"。
     */
    @Test
    void 卡在STARTING超过两份预算的标FAILED() {
        when(mapper.selectStuck(anyLong())).thenReturn(scanned(row(SandboxStates.STARTING,
            LocalDateTime.now().plusMinutes(20), DEFAULT_STUCK_THRESHOLD + 1)));   // 281 秒

        reaper.sweep();

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.FAILED), reason.capture());
        assertThat(reason.getValue()).contains("STARTING 卡死").contains("280 秒");
    }

    @Test
    void 删Pod抛异常也要把行收成终态() {
        gateway.failDelete = new IllegalStateException("集群不可达");
        when(mapper.selectExpired()).thenReturn(scanned(row(SandboxStates.RUNNING,
            LocalDateTime.now().minusMinutes(1), 600)));

        reaper.sweep();

        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.LOST), contains("集群不可达"));
    }

    @Test
    void 单行异常不影响其余行被回收() {
        Sandbox first = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        first.setId(1L);
        Sandbox second = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        second.setId(2L);
        when(mapper.selectExpired()).thenReturn(scanned(first, second));
        when(mapper.markTerminal(eq(1L), anyString(), anyString()))
            .thenThrow(new IllegalStateException("行一写不进去"));

        reaper.sweep();

        verify(mapper).markTerminal(eq(2L), eq(SandboxStates.LOST), anyString());
    }

    // ------------------------------------------------------------------ RELEASING 那一类（Ruling 41）

    /**
     * RELEASING 每轮都收、终态是 RELEASED，而且<b>原来那句 stop_reason 必须留住</b>：
     * Task 13 在那一行上写的是"建沙盒失败：…；日志尾部=…"（或调用方给的停止原因），
     * 那是 spec §6 点名的证据；回收器只能往后追加自己那句结论。
     *
     * <p>这一行的 {@code expires_at} 还有一整段 TTL（1800 秒）——按 TTL 扫等于让这个 Agent 白等半小时。
     */
    @Test
    void RELEASING行下一轮就收并留住原来的停止原因() {
        when(mapper.selectReleasing()).thenReturn(scanned(row(SandboxStates.RELEASING,
            LocalDateTime.now().plusSeconds(1800), 30, "建沙盒失败：等就绪超时；日志尾部=ModuleNotFoundError")));

        reaper.sweep();

        assertThat(gateway.calls).as("先删 Pod 再打终态，不留孤儿容器").contains("delete:sbx-a3-s5");
        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.RELEASED), reason.capture());
        assertThat(reason.getValue())
            .startsWith("建沙盒失败：等就绪超时")
            .contains("日志尾部=ModuleNotFoundError")
            .contains("兜底回收");
        // 这一档是"停"，不是"建失败"：写 FAILED 会把 spec §6 的语义搞混
        verify(mapper, never()).markTerminal(any(), eq(SandboxStates.FAILED), anyString());
    }

    /** 删失败但对账确认 Pod 已经没了 → 照样收口成 RELEASED，并把"删除没回话"追加进原因。 */
    @Test
    void RELEASING删不掉而对账说没了的照样收成RELEASED() {
        gateway.failDelete = new IllegalStateException("删除 Pod 失败：pods is forbidden");
        gateway.gone = true;
        when(mapper.selectReleasing()).thenReturn(scanned(row(SandboxStates.RELEASING,
            LocalDateTime.now().plusSeconds(1800), 30, "任务结束")));

        reaper.sweep();

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.RELEASED), reason.capture());
        assertThat(reason.getValue()).startsWith("任务结束").contains("删除 Pod 失败：pods is forbidden");
    }

    /**
     * 删不掉而对账又说 Pod 还在（多半是整个集群连不上）时<b>本轮不收</b>：
     * 那一刻判 RELEASED 是撒谎（容器还在吃节点），判 LOST 又会被"集群恢复"打脸。
     * 什么都不写，这一行的 TTL 还在，最坏由过期那一轮收成 LOST——那就是 RELEASING 停留的上限。
     */
    @Test
    void RELEASING删不掉而Pod还在时本轮不收下一轮再来() {
        gateway.failDelete = new IllegalStateException("集群不可达");
        gateway.gone = false;
        when(mapper.selectReleasing()).thenReturn(scanned(row(SandboxStates.RELEASING,
            LocalDateTime.now().plusSeconds(1800), 30, "任务结束")));

        reaper.sweep();

        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("RELEASING").contains("本轮不收"));
    }

    /** Error（不是 RuntimeException）从删除里出来时，这一行仍然要收成终态——额度比一次栈更重要。 */
    @Test
    void RELEASING删除炸出Error时照样收口而不把Error抛出去() {
        gateway.failDeleteError = new NoClassDefFoundError("fabric8 的依赖不在类路径里");
        gateway.gone = true;      // 对账说没了，那就收
        when(mapper.selectReleasing()).thenReturn(scanned(row(SandboxStates.RELEASING,
            LocalDateTime.now().plusSeconds(1800), 30, "")));

        reaper.sweep();

        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.RELEASED), contains("fabric8 的依赖不在类路径里"));
    }

    // ------------------------------------------------------------------ 判据与副作用的边界

    /**
     * 读不到集群时<b>不</b>判丢失：那一档会把好好跑着的沙盒收成 LOST，
     * 而 LOST 之后没有任何东西能把那个还在跑的容器对上号（误杀一侧的错，比多等一轮严重）。
     */
    @Test
    void 集群读不到时不判丢失() {
        when(clusterReader.require("orbstack")).thenThrow(new IllegalStateException("集群 orbstack 不在表里"));
        gateway.gone = true;      // 就算假设有答复，也不许走到那一步
        when(mapper.selectActiveRunning()).thenReturn(scanned(
            row(SandboxStates.RUNNING, LocalDateTime.now().plusMinutes(20), 60)));

        reaper.sweep();

        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text).contains("本轮跳过"));
    }

    /**
     * 一行读不到集群不能把整轮拖住：过期/卡死那一类<b>照收</b>（删不掉也收），
     * 因为留一条永远非终态的行等于把这个 Agent 的 1:1 额度永久占住；
     * 那个够不着的容器有 {@code activeDeadlineSeconds} 兜底，K8s 自己会收。
     */
    @Test
    void 一个集群坏掉不影响别处的行被回收() {
        gateway.failClusterFor = "orbstack";      // 这个集群的每次调用都炸
        Sandbox brokenCluster = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        brokenCluster.setId(1L);
        Sandbox other = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        other.setId(2L);
        other.setConnCode("good");
        when(mapper.selectExpired()).thenReturn(scanned(brokenCluster, other));
        K8sCluster good = new K8sCluster();
        good.setConnCode("good");
        when(clusterReader.require("good")).thenReturn(good);

        reaper.sweep();

        verify(mapper).markTerminal(eq(2L), eq(SandboxStates.LOST), anyString());
        verify(mapper).markTerminal(eq(1L), eq(SandboxStates.LOST), contains("集群 orbstack 不可达"));
        assertThat(gateway.calls).contains("delete:sbx-a3-s5");   // 好的那个集群删过了
    }

    /**
     * 过期那一类同样留住原来的停止原因（那一列此时多半是 {@code release()} 写的正常停止原因），
     * 只在后面追加自己的结论。
     */
    @Test
    void 过期那一类也只追加不改写原来的停止原因() {
        when(mapper.selectExpired()).thenReturn(scanned(row(SandboxStates.RUNNING,
            LocalDateTime.now().minusMinutes(1), 600, "任务结束")));

        reaper.sweep();

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.LOST), reason.capture());
        assertThat(reason.getValue()).startsWith("任务结束").contains("超时未回收");
    }

    /**
     * Ruling 57（假 LOST 窗口）：{@code selectExpired} 交出这一行时它确实过了 {@code expires_at}，
     * 而在回收器删 Pod <b>之前</b>，另一条线程的 {@code acquire} 把 {@code expires_at} 顺延到了将来——
     * 此刻这一行是<b>活着而且正在被人用</b>的。
     *
     * <p>{@code markTerminal} 那道守卫只重assert"仍在非终态里"，<b>不</b>重assert"当初 qualify 它进这一类
     * 扫描的条件"，所以光靠守卫会把一条活沙盒删掉容器再记成 LOST——而 spec 说的正是这一档比多等一轮更糟
     * （LOST 之后没有任何东西能把那个容器再对上号）。修法按裁定：<b>删除之前按 id 重读</b>，
     * {@code state} 或 {@code expires_at} 与扫描快照不一致就跳过本轮并记一行日志；不给回收器另造一条
     * 带 {@code expires_at < NOW(3)} 的终态 UPDATE（那等于在 {@code markTerminal} 旁边放第二个真相）。
     */
    @Test
    void 过期行在扫描后被顺延的跳过本轮既不删Pod也不写终态() {
        Sandbox expired = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        scanned(expired);
        when(mapper.selectExpired()).thenReturn(List.of(expired));
        // 扫描之后、删除之前：一次 acquire 把这一行顺延到了将来
        when(mapper.selectById(5L)).thenReturn(rereadAs(expired, SandboxStates.RUNNING,
            LocalDateTime.now().plusMinutes(20)));

        reaper.sweep();

        assertThat(gateway.calls).as("跳过本轮 = 一次 Pod 都不许删（删掉的就是正在用的那个容器）").isEmpty();
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .as("跳过要说得出原因，否则运维只看见这一行莫名多活了一轮").contains("跳过")
            .contains("id=5").contains("expires_at"));
    }

    /**
     * Ruling 57 的另一侧：{@code expires_at} 没动而 {@code state} 被改走了（这里演调用方的
     * {@code release()} 正好打上 RELEASING）。同一道重读守卫都挡得下来——"这一行还归不归本轮扫描管"
     * 问的就是这两列，它们正是 {@code selectExpired} 的谓词。
     */
    @Test
    void 过期行在扫描后被改走状态的同样跳过本轮() {
        Sandbox expired = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        scanned(expired);
        when(mapper.selectExpired()).thenReturn(List.of(expired));
        when(mapper.selectById(5L)).thenReturn(rereadAs(expired, SandboxStates.RELEASING, expired.getExpiresAt()));

        reaper.sweep();

        assertThat(gateway.calls).as("正在被别人停的行不由这一类收").isEmpty();
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("跳过").contains("id=5").contains("RELEASING"));
    }

    /**
     * Ruling 57 同一道守卫在 {@code settleReleasing} 那一侧：RELEASING 行被改回 RUNNING
     * （{@code transition} 不审查 {@code to}，{@code RELEASED→RUNNING} 那种复活它照样改得动，
     * 见 {@code SandboxMapper} 的注释）。这一类原本"每轮即收"，而<b>此刻</b>那一行又归调用方用了——
     * 照旧去删就是把正在跑的容器删掉。
     */
    @Test
    void 正在通行在扫描后被改回RUNNING的跳过本轮不删那个容器() {
        Sandbox releasing = row(SandboxStates.RELEASING, LocalDateTime.now().plusSeconds(1800), 30, "任务结束");
        scanned(releasing);
        when(mapper.selectReleasing()).thenReturn(List.of(releasing));
        when(mapper.selectById(5L)).thenReturn(rereadAs(releasing, SandboxStates.RUNNING,
            releasing.getExpiresAt()));

        reaper.sweep();

        assertThat(gateway.calls).as("行又归调用方用了：删掉的就是正在跑的那个容器").isEmpty();
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("跳过").contains("id=5").contains("RUNNING"));
    }

    /**
     * 重读问不到东西（行被逻辑删了、或那一趟读自己炸了）时同样<b>跳过</b>而不是照着旧快照收：
     * 这一层"误杀比多等一轮贵"的口径（见 {@link #集群读不到时不判丢失()}）在这儿再走一遍。
     */
    @Test
    void 重读问不到这一行时跳过本轮() {
        Sandbox expired = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        scanned(expired);
        when(mapper.selectExpired()).thenReturn(List.of(expired));
        when(mapper.selectById(5L)).thenThrow(new IllegalStateException("cue_sandbox 连不上"));

        reaper.sweep();

        assertThat(gateway.calls).isEmpty();
        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text).contains("跳过").contains("id=5"));
    }

    /**
     * {@code stop_reason} 是 VARCHAR(512)，而 Task 13 写进去的那句最长 503：预算不够时回收器
     * <b>既不追加也不截短</b>——留头截尾会精准切掉"；日志尾部=…"那一段（spec §6 点名要的正是它），
     * 而别人的证据一旦被截掉就再也拼不回来。
     *
     * <p>Ruling 58：但"不追加"不能就此了结。以前这一条的注释写着"回收器自己那句在成功那条 INFO 里还有
     * 一份"，那句话是<b>假的</b>：{@code preserve} 放弃追加时 {@code stored == existing}，而成功那条 INFO
     * 打的正是 {@code stored} —— 于是回收器那句结论既没进列也没进日志，运维两头都问不到。
     * 现在放弃追加时单独记一条 WARN，点名是哪一行、丢了哪一句。
     */
    @Test
    void 原话占满预算时不追加也不截短() {
        String original = "建沙盒失败：等就绪超时；日志尾部=OOMKilled " + "x".repeat(455);
        when(mapper.selectReleasing()).thenReturn(scanned(row(SandboxStates.RELEASING,
            LocalDateTime.now().plusSeconds(1800), 30, original)));

        reaper.sweep();

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.RELEASED), reason.capture());
        assertThat(reason.getValue())
            .as("一个字都不许动：这一句的尾部就是证据")
            .isEqualTo(original);
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .as("Ruling 58：放弃追加时必须单独有一条 WARN——列里没有它，成功那条 INFO 打的也没进列的那份")
            .contains("没进 stop_reason").contains("id=5").contains("兜底回收"));
    }

    /**
     * 判"卡住"的阈值是 <b>2 × Task 13 的 {@code startingBudgetSeconds}</b>（默认 280 秒），
     * 两个项各自都要在断言里说清（Ruling 48）：
     * <ul>
     *   <li>1 × 预算（140 秒）= {@code waitReady} 的最坏墙上时间（就绪超时 120 + 收敛窗口 15 + 一轮在途 5），
     *       由 {@link SandboxLifecycle#startingBudgetSeconds} 给出，本类不抄数字（同复核 M5）；</li>
     *   <li>那份 <b>×2</b> 因子盖的是 {@code createPod} <b>自己</b>的墙上时间——预算不含它，而 SQL 比的是
     *       {@code create_time}，计时从 {@code reserve()} 插行那一刻就开始了。只给 1 × 预算时，
     *       一次慢而合法的建立（集群排队慢、API Server 往返慢）会在另一条线程还在等 /healthz 的时候
     *       被删掉 Pod、收成 FAILED。</li>
     * </ul>
     * 计划正文那个字面量 10 分钟也不是答案：它对真卡死的行太宽，而写死之后网关调窗口这里不会跟着动。
     */
    @Test
    void 卡死的阈值是两份建Pod预算而不是一倍也不是十分钟() {
        reaper.sweep();

        assertThat(SandboxLifecycle.startingBudgetSeconds(new SandboxProperties()))
            .as("预算本身 = 120 + 15 + 5，不含 createPod 的往返").isEqualTo(DEFAULT_STARTING_BUDGET);
        // 阈值就是实现传进 SQL 的那个参数：这里只钉"传的是两份预算"（本类常量再和自己比一次是恒真式，
        // 复核采纳的 minor 1 已把它删掉），两侧都红得起来的是下面那两条
        verify(mapper).selectStuck(DEFAULT_STUCK_THRESHOLD);
    }

    /**
     * 阈值的<b>两侧</b>都要红得起来：一行还在合法建立窗口内（预算 + 1 秒 = 141 秒）<b>不许</b>被收，
     * 一行过了两份预算（281 秒）<b>必须</b>被收。
     *
     * <p>桩按 SQL 的谓词写（{@code create_time < NOW(3) - INTERVAL ? SECOND}）：把两行按<b>实现传进来的
     * 那个秒数</b>过滤，于是"收不收"由实现算出的阈值决定，而不是由测试里写死的名单决定。
     * 把 ×2 因子删掉（阈值退回 140），第一行就会进名单，这条当场红。
     *
     * <p>两行各有各的 {@code pod_name}（复核采纳的 minor 2）：不然"没收的那行一次都不许删"只能靠
     * <b>删除次数</b>证明，删掉哪个容器是问不出来的——同名时"删了卡住那行"和"删了还在建那行"绿得一模一样。
     */
    @Test
    void 合法窗口内的慢建立不收而过了两份预算的才收() {
        Sandbox slowButLegal = row(SandboxStates.STARTING,
            LocalDateTime.now().plusMinutes(30), DEFAULT_STARTING_BUDGET + 1);      // 141 秒：还在建
        slowButLegal.setPodName("sbx-a3-s5-slow");
        Sandbox reallyStuck = row(SandboxStates.STARTING,
            LocalDateTime.now().plusMinutes(30), DEFAULT_STUCK_THRESHOLD + 1);      // 281 秒：建不动了
        reallyStuck.setId(6L);
        reallyStuck.setPodName("sbx-a3-s6-stuck");
        scanned(slowButLegal, reallyStuck);
        when(mapper.selectStuck(anyLong())).thenAnswer(invocation -> {
            long thresholdSeconds = invocation.getArgument(0, Long.class);
            LocalDateTime cutOff = LocalDateTime.now().minusSeconds(thresholdSeconds);
            return java.util.stream.Stream.of(slowButLegal, reallyStuck)
                .filter(sandbox -> sandbox.getCreateTime().isBefore(cutOff))
                .toList();
        });

        reaper.sweep();

        verify(mapper, never()).markTerminal(eq(5L), anyString(), anyString());
        verify(mapper).markTerminal(eq(6L), eq(SandboxStates.FAILED), contains("STARTING 卡死"));
        assertThat(gateway.calls).as("删的必须是卡住那一个容器，而还在建的那行一个都不许碰")
            .containsExactly("delete:sbx-a3-s6-stuck");
    }

    /** 改配置就等于改阈值：这条钉住"数值来自 SandboxProperties"，而不是某个类里的一次加法。 */
    @Test
    void 阈值跟着就绪超时一起动() {
        properties.setPodReadyTimeoutSeconds(300L);   // 预算 320，阈值 640

        reaper.sweep();

        verify(mapper).selectStuck(640L);
    }

    /**
     * 扫描顺序是"正在停 → 对账 → 卡住 → 过期"（Ruling 60：卡住提到过期之前）。
     *
     * <p>"正在停"排第一：一行 RELEASING 同时也在 TTL 之外时，先按 RELEASED 收口才留得住那一行原来的
     * 停止原因，而不是让过期那一轮拿着一份先取好的旧结果把它写成 LOST。
     *
     * <p>"对账"排第二（复核采纳的 minor 3）：对账与过期<b>两类都写 LOST</b>，而后写的那一次
     * {@code markTerminal} 在真库里落 0 行（{@code active_flag} 已经被第一次写拿走）——所以顺序决定了
     * 哪一句留得下。既过期又被驱逐的一行，"不在集群里（驱逐/OOMKilled），pod_uid=…"比"超时未回收"
     * 有信息量得多（后者把真实死因盖掉了），因此对账那一类必须先跑。
     *
     * <p>"卡住"排第三（Ruling 60）：它写 FAILED、"超时未回收"写 LOST，同一行两类都看见时同样只有先写的
     * 那句留得下。一条 RESERVED/STARTING 的行过了 TTL 就说明它从来没起来过——"卡死…Pod 没能起来"
     * 说清了这一点，而"超时未回收"把人指向 TTL 而不是建 Pod，信息量大的那一类先跑。
     */
    @Test
    void 扫描顺序是正在停对账卡住过期() {
        var order = inOrder(mapper);
        when(mapper.selectReleasing()).thenReturn(scanned(row(SandboxStates.RELEASING,
            LocalDateTime.now().minusMinutes(1), 600, "")));

        reaper.sweep();

        order.verify(mapper).selectReleasing();
        order.verify(mapper).selectActiveRunning();
        order.verify(mapper).selectStuck(anyLong());
        order.verify(mapper).selectExpired();
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.RELEASED), anyString());
        verify(mapper, never()).markTerminal(any(), eq(SandboxStates.LOST), anyString());
    }

    /**
     * 新顺序（Ruling 60）的实际后果：一行 RESERVED/STARTING <b>既</b>过了 TTL <b>又</b>超过卡死阈值时，
     * 落进 {@code stop_reason} 的是"卡死…Pod 没能起来"（FAILED），不是"超时未回收（expires_at 已过）"。
     * 后者把真实死因盖成"没人来停"，运维按它只会去查 TTL 不会去查建 Pod。
     *
     * <p>桩按真库的形状给：两类扫描交出的都是<b>扫描那一刻</b>的旧快照（所以两类都看见这一行），
     * 第二次 {@code markTerminal} 覆写成返回 0 行——那正是 {@code active_flag = 1} 在那一刻的作用。
     */
    @Test
    void 既过期又卡死的那行留下的是卡死那句而不是超时未回收() {
        Sandbox swept = row(SandboxStates.STARTING, LocalDateTime.now().minusMinutes(1),
            DEFAULT_STUCK_THRESHOLD + 1);
        scanned(swept);                     // 账本里就这一行：重读时原样还回，两类都该收它
        when(mapper.selectStuck(anyLong())).thenReturn(List.of(swept));
        when(mapper.selectExpired()).thenReturn(List.of(swept));
        when(mapper.markTerminal(any(), anyString(), anyString())).thenReturn(1, 0);

        reaper.sweep();

        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(mapper, times(2)).markTerminal(eq(5L), anyString(), written.capture());
        assertThat(written.getAllValues().get(0))
            .as("第一句才是落得下的那一句（第二次在真库里落 0 行）")
            .contains("卡死").contains("Pod 没能起来");
        assertThat(written.getAllValues().get(1)).contains("超时未回收");
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.FAILED), anyString());
        verify(mapper, times(1)).markTerminal(eq(5L), eq(SandboxStates.LOST), anyString());
    }

    /**
     * 顺序里那一条的实际后果（复核采纳的 minor 3）：一行<b>既</b>在 TTL 之外<b>又</b>已经被驱逐时，
     * 落进 {@code stop_reason} 的是对账那句（带 {@code pod_uid}，运维能上集群核对），不是"超时未回收"。
     *
     * <p>桩按真库的形状给：两类扫描交出的都是<b>扫描那一刻</b>的旧快照（所以两类都看见这一行），
     * 而第二次 {@code markTerminal} 覆写成返回 0 行——那正是 {@code active_flag = 1} 在那一刻的作用
     * （第一次写已经把行送进终态）。换句话说"谁先写"就是"谁留得下"。
     */
    @Test
    void 既过期又被驱逐的那行留下的是对账那句而不是超时未回收() {
        Sandbox swept = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        scanned(swept);                     // 账本里就这一行：重读时原样还回，两类都该收它
        when(mapper.selectActiveRunning()).thenReturn(List.of(swept));
        when(mapper.selectExpired()).thenReturn(List.of(swept));
        gateway.gone = true;                              // 对账说：那个 Pod 已经不在集群里了
        when(mapper.markTerminal(any(), anyString(), anyString())).thenReturn(1, 0);

        reaper.sweep();

        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(mapper, times(2)).markTerminal(eq(5L), eq(SandboxStates.LOST), written.capture());
        assertThat(written.getAllValues().get(0))
            .as("第一句才是落得下的那一句（第二次在真库里落 0 行）")
            .contains("不在集群里").contains("pod_uid=uid-5");
        assertThat(written.getAllValues().get(1)).contains("超时未回收");
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text).contains("影响 0 行"));
    }

    /** 一句都没有的 RELEASING 行（老数据）：终态原因不能是空串，得说清是谁收的。 */
    @Test
    void 原来的停止原因是空串时收口原因仍然说清来路() {
        when(mapper.selectReleasing()).thenReturn(scanned(row(SandboxStates.RELEASING,
            LocalDateTime.now().plusSeconds(1800), 30, "")));

        reaper.sweep();

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.RELEASED), reason.capture());
        assertThat(reason.getValue()).isNotBlank().startsWith("兜底回收");
    }

    /** 查询本身抛了（库抖一下）也不能把整轮炸没：四类各归各，剩下的下一轮再来。 */
    @Test
    void 一条查询失败时其余三类照扫() {
        when(mapper.selectExpired()).thenThrow(new IllegalStateException("cue_sandbox 连不上"));
        when(mapper.selectActiveRunning()).thenReturn(scanned(
            row(SandboxStates.RUNNING, LocalDateTime.now().plusMinutes(20), 60)));
        gateway.gone = true;

        reaper.sweep();

        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.LOST), contains("不在集群里"));
    }

    /**
     * 最后一道隔离：连"这一行本身是个怪东西"（驱动映射出 null、字段撑不住）都不许带走整轮扫描。
     * 兜底回收器自己是没有人兜底的——它中断一轮，等于那一轮里所有 Agent 的额度都没人还。
     */
    @Test
    void 一行是null时不许带走整轮扫描() {
        Sandbox first = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        first.setId(1L);
        Sandbox third = row(SandboxStates.RUNNING, LocalDateTime.now().minusMinutes(1), 600);
        third.setId(3L);
        scanned(first, third);              // null 那一行不进账本：它连 id 都没有，重读也无从问起
        when(mapper.selectExpired()).thenReturn(java.util.Arrays.asList(first, null, third));

        reaper.sweep();

        verify(mapper).markTerminal(eq(1L), eq(SandboxStates.LOST), anyString());
        verify(mapper).markTerminal(eq(3L), eq(SandboxStates.LOST), anyString());
    }

    /**
     * 终态那条写自己失败时（连接断了、列撑不住）唯一还剩的证据就是日志，而它必须是 ERROR 并说清后果：
     * 这一行还留在非终态里占着 {@code uk_agent_active}，只有下一轮能救（口径同 Task 13 的 release）。
     */
    @Test
    void 终态写不进去时日志要说清是额度还被占着而不是已经收完() {
        when(mapper.selectExpired()).thenReturn(scanned(row(SandboxStates.RUNNING,
            LocalDateTime.now().minusMinutes(1), 600)));
        when(mapper.markTerminal(any(), anyString(), anyString()))
            .thenThrow(new IllegalStateException("cue_sandbox 连不上"));

        reaper.sweep();

        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .contains("沙盒终态写不进去").contains("1:1 额度"));
        assertThat(loggedMessages()).noneSatisfy(text -> assertThat(text).contains("沙盒回收 id=5"));
    }

    /**
     * {@code markTerminal} 落 0 行是"这一行已经不在非终态里"（并发另一方或上一轮收的），
     * 不许照着成功那一路再记一句"沙盒回收 … -&gt; LOST"——那是给对账留一条根本没发生过的收口。
     */
    @Test
    void 终态那条写落下0行时不许记成自己收的() {
        when(mapper.selectExpired()).thenReturn(scanned(row(SandboxStates.RUNNING,
            LocalDateTime.now().minusMinutes(1), 600)));
        when(mapper.markTerminal(any(), anyString(), anyString())).thenReturn(0);

        reaper.sweep();

        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text).contains("影响 0 行"));
        assertThat(loggedMessages()).noneSatisfy(text -> assertThat(text).contains("沙盒回收 id=5"));
    }

    /** 查询回 null（MyBatis 正常不会，但这一层不许因此 NPE）。 */
    @Test
    void 查询返回null时整轮空转不抛() {
        when(mapper.selectReleasing()).thenReturn(null);
        when(mapper.selectExpired()).thenReturn(null);
        when(mapper.selectStuck(anyLong())).thenReturn(null);
        when(mapper.selectActiveRunning()).thenReturn(null);

        reaper.sweep();

        verify(mapper, never()).markTerminal(any(), anyString(), anyString());
    }
}
