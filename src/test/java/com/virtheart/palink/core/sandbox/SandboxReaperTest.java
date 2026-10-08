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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 回收器是唯一防线：Agent 线程崩了不会走 finally（spec §3.3）。它收四类：
 * 过期（expires_at 已过）、卡住（RESERVED/STARTING 超过建 Pod 的耐心）、丢失（账上活着而集群里没了）、
 * <b>正在停</b>（RELEASING 行——下一轮就收，不看 {@code expires_at}，Ruling 41）。
 *
 * <p>要钉的是"标 LOST 之前先删 Pod"和"删不掉也要标 LOST"：
 * 前者不留孤儿容器，后者不出现"账上永远非终态"的行——那会把这个 Agent 的 1:1 额度永久占住。
 *
 * <p>RELEASING 那一类有两个专属要求：终态是 <b>RELEASED</b>（这一档是"停"而不是"建失败"），
 * 且 {@code stop_reason} 要留住原来那句（Task 13 已经把"建沙盒失败：…日志尾部=…"或调用方的停止原因
 * 写进去了），回收器只<b>往后追加</b>自己的那句话。
 *
 * <p>还有两条是这一层最容易写错的：单行失败不许中断整轮扫描（一个集群读不到不能把别的 Agent 也拖住），
 * 以及<b>读不到集群时不许判丢失</b>（那会把好好跑着的沙盒收成 LOST——误杀一侧的错）。
 *
 * <p>桩的形状：{@link Recorder} 把"回收器只该做的两件事"（删 Pod、问在不在）录下来，
 * 其余网关方法一律桩成当场炸——取日志、建 Pod 都不是这一层的活儿（同 SandboxLifecycleTest 的 M11 口径）。
 */
class SandboxReaperTest {

    /** 失败路径本来就要打 warn/error；把这一层的日志收进内存而不是刷进裸跑输出（同 SandboxLifecycleTest）。 */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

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

    @Test
    void 过期的一律收掉并标LOST() {
        when(mapper.selectExpired()).thenReturn(List.of(row(SandboxStates.RUNNING,
            LocalDateTime.now().minusMinutes(1), 600)));

        reaper.sweep();

        assertThat(gateway.calls).contains("delete:sbx-a3-s5");
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.LOST), contains("超时未回收"));
    }

    @Test
    void 还没过期且集群里还在的不动() {
        gateway.gone = false;      // 集群里还在
        when(mapper.selectActiveRunning()).thenReturn(List.of(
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
        when(mapper.selectActiveRunning()).thenReturn(List.of(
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

    @Test
    void 卡在STARTING超过建Pod耐心的标FAILED() {
        when(mapper.selectStuck(anyLong())).thenReturn(List.of(row(SandboxStates.STARTING,
            LocalDateTime.now().plusMinutes(20), 600)));   // 建 Pod 已 10 分钟

        reaper.sweep();

        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.FAILED), contains("STARTING 卡死"));
    }

    @Test
    void 删Pod抛异常也要把行收成终态() {
        gateway.failDelete = new IllegalStateException("集群不可达");
        when(mapper.selectExpired()).thenReturn(List.of(row(SandboxStates.RUNNING,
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
        when(mapper.selectExpired()).thenReturn(List.of(first, second));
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
        when(mapper.selectReleasing()).thenReturn(List.of(row(SandboxStates.RELEASING,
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
        when(mapper.selectReleasing()).thenReturn(List.of(row(SandboxStates.RELEASING,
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
        when(mapper.selectReleasing()).thenReturn(List.of(row(SandboxStates.RELEASING,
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
        when(mapper.selectReleasing()).thenReturn(List.of(row(SandboxStates.RELEASING,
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
        when(mapper.selectActiveRunning()).thenReturn(List.of(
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
        when(mapper.selectExpired()).thenReturn(List.of(brokenCluster, other));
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
        when(mapper.selectExpired()).thenReturn(List.of(row(SandboxStates.RUNNING,
            LocalDateTime.now().minusMinutes(1), 600, "任务结束")));

        reaper.sweep();

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.LOST), reason.capture());
        assertThat(reason.getValue()).startsWith("任务结束").contains("超时未回收");
    }

    /**
     * {@code stop_reason} 是 VARCHAR(512)，而 Task 13 写进去的那句最长 503：预算不够时回收器
     * <b>既不追加也不截短</b>。留头截尾会精准切掉"；日志尾部=…"那一段（spec §6 点名要的正是它），
     * 而回收器自己那句在成功那条 INFO 里还有一份——两边比较，丢自己的那句才是便宜的那一侧。
     */
    @Test
    void 原话占满预算时不追加也不截短() {
        String original = "建沙盒失败：等就绪超时；日志尾部=OOMKilled " + "x".repeat(455);
        when(mapper.selectReleasing()).thenReturn(List.of(row(SandboxStates.RELEASING,
            LocalDateTime.now().plusSeconds(1800), 30, original)));

        reaper.sweep();

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.RELEASED), reason.capture());
        assertThat(reason.getValue())
            .as("一个字都不许动：这一句的尾部就是证据")
            .isEqualTo(original);
        assertThat(reason.getValue()).hasSizeLessThanOrEqualTo(512);
        assertThat(loggedMessages()).anySatisfy(text -> assertThat(text)
            .as("回收器那句虽然没进列，日志里还有一份").contains("沙盒回收 id=5").contains("RELEASED"));
    }

    /**
     * 判"卡住"的那条耐心是 Task 13 的 {@code startingBudgetSeconds}（就绪超时 + ready 之后的收敛窗口），
     * <b>不是</b>计划正文里那个字面量 10 分钟：抄成常量的话，网关把收敛窗口调大而这里没跟着动，
     * 回收器就会在还在等 /healthz 的那一轮把行收掉（同复核 M5 的口径，测试对 1800 那种 TTL 两种值都绿）。
     */
    @Test
    void 卡住的耐心是从建Pod预算来的而不是写死的十分钟() {
        long budget = SandboxLifecycle.startingBudgetSeconds(properties);

        reaper.sweep();

        assertThat(budget).as("默认配置下是 120 + 15 + 5 秒").isEqualTo(140L);
        verify(mapper).selectStuck(budget);
    }

    /** 改配置就等于改耐心：这条钉住"数值来自 SandboxProperties"，而不是某个类里的一次加法。 */
    @Test
    void 耐心跟着就绪超时一起动() {
        properties.setPodReadyTimeoutSeconds(300L);

        reaper.sweep();

        verify(mapper).selectStuck(320L);
    }

    /**
     * 扫描顺序是"正在停"在前：一行 RELEASING 同时也在 TTL 之外时，先按 RELEASED 收口（保住原因），
     * 而不是让过期那一轮拿着一份先取好的旧结果把它写成 LOST。
     */
    @Test
    void 正在停那一类排在过期之前() {
        var order = inOrder(mapper);
        when(mapper.selectReleasing()).thenReturn(List.of(row(SandboxStates.RELEASING,
            LocalDateTime.now().minusMinutes(1), 600, "")));

        reaper.sweep();

        order.verify(mapper).selectReleasing();
        order.verify(mapper).selectExpired();
        order.verify(mapper).selectStuck(anyLong());
        order.verify(mapper).selectActiveRunning();
        verify(mapper).markTerminal(eq(5L), eq(SandboxStates.RELEASED), anyString());
        verify(mapper, never()).markTerminal(any(), eq(SandboxStates.LOST), anyString());
    }

    /** 一句都没有的 RELEASING 行（老数据）：终态原因不能是空串，得说清是谁收的。 */
    @Test
    void 原来的停止原因是空串时收口原因仍然说清来路() {
        when(mapper.selectReleasing()).thenReturn(List.of(row(SandboxStates.RELEASING,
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
        when(mapper.selectActiveRunning()).thenReturn(List.of(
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
        when(mapper.selectExpired()).thenReturn(List.of(row(SandboxStates.RUNNING,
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
        when(mapper.selectExpired()).thenReturn(List.of(row(SandboxStates.RUNNING,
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
