package com.virtheart.palink.core.sandbox;

import cn.hutool.core.util.StrUtil;
import com.virtheart.palink.core.k8s.K8sClusterReader;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.SandboxMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 兜底回收：Agent 线程崩了不会走 finally，这一轮扫描是唯一防线（spec §3.3、§6）。
 *
 * <p>四类目标：过期（{@code expires_at} 已过）、卡住（RESERVED/STARTING 超过<b>两份</b>建沙盒的最坏墙上
 * 时间，见 {@link #sweep()}）、丢失（账上 RUNNING 但集群里已经没了——节点驱逐、OOMKilled 都走这一类）、
 * <b>正在停</b>（RELEASING：下一轮即收，不看 {@code expires_at}。建 Pod 结果未知那一档留下的行，
 * TTL 是 1800 秒，按 TTL 扫等于把这个 Agent 白卡半小时——Ruling 41）。
 *
 * <p><b>RELEASING 停留的上限是 {@code expires_at}（≤1800 秒），不是 {@code startingBudgetSeconds()}</b>
 * （Ruling 47，见 {@link #settleReleasing}）。那条预算说的是<b>建</b>一个沙盒的最坏耗时，拿它当
 * <b>停</b>的上限是类别错误：一次慢但正常的 {@code release()}（删除要等集群超时）会被判成"停不动了"。
 *
 * <p>收法一律是"先删 Pod，再标终态"，且<b>删不掉也标终态</b>：账上留一条永远非终态的行，
 * 等于把这个 Agent 的 1:1 额度永久占住，比留一个孤儿容器更严重
 * （孤儿容器有 {@code activeDeadlineSeconds} 兜底，K8s 自己会收）。
 * 每一处都在这两侧之间选了边，注释里写清选的是哪一侧：
 * <ul>
 *   <li>{@link #settle} 与 {@link #settleReleasing} 里"删不掉也收口"选的是<b>放额度走</b>
 *       （代价：可能漏一个容器，由 K8s 收）；</li>
 *   <li>{@link #isGone} 里"读不到集群就不判丢失"选的是<b>不误杀</b>
 *       （代价：那一行多留一轮，最坏由 {@code expires_at} 兜住）；</li>
 *   <li>{@link #settleReleasing} 里"删不掉而 Pod 还在 → 本轮不收"同样选的是<b>不多写一句假话</b>
 *       （代价：同上，一轮）。</li>
 * </ul>
 *
 * <p><b>回收器写进 {@code stop_reason} 的那句是刻意的覆盖，不是疏漏</b>（Ruling 49）：
 * {@code cue_sandbox.sql} 的列注释约定"空串 = 正常停止"，而一条空着的 {@code stop_reason} 被回收器收走时
 * 会被换成"兜底回收：…"/"超时未回收…"。这里<b>以覆盖为空串为正确行为</b>——一条非空的回收器叙述是
 * "调用方的 {@code finally} 没跑成"的唯一证据（跑成了就轮不到回收器动这一行）。
 * 因此"是否正常停止"的权威信号是<b>终态 {@code RELEASED}</b>（连带 {@code released_at} 已落），
 * <b>不是</b> {@code stop_reason} 空不空。观测面与 Task 15 的文案都按状态判，不按那列判。
 *
 * <p>判"丢失"的三条判据（查不到 / uid 不同 / phase 是 Failed 或 Succeeded）在网关那一侧
 * （{@link Fabric8SandboxGateway#podGone}，Ruling 46）——被驱逐与 OOMKilled 的 Pod 对象<b>仍然存在</b>，
 * 本层只看"同名还在不在"就会永远收不掉一个已经死掉的沙盒。
 *
 * <p>单行失败不影响其余行（{@link #forEachRow}），一条查询失败也不影响其余三类（{@link #rows}）：
 * 一个坏集群不能把所有 Agent 的额度一起拖住。Error 也接——{@code NoClassDefFoundError} 落在
 * 响应反序列化那一侧是这一支计划已经见过的真实形态（Task 12/13），让它逃出去等于中断整轮扫描。
 *
 * <p>不加事务、不加分布式锁：每条写自己都是带条件的守卫式更新（{@code markTerminal} 收
 * {@code active_flag = 1}），并发两轮回收器同时动一行时只有一条写落得下，落不下的那条返回 0 行。
 *
 * <p>扫描不带 {@code LIMIT}：少收一行就等于那个 Agent 永久拿不到沙盒，一轮必须扫完。
 */
@Slf4j
@Component
public class SandboxReaper {

    /** {@code cue_sandbox.stop_reason} 是 VARCHAR(512)，与 Task 13 用同一档预算（超长由 MySQL 直接拒）。 */
    private static final int STOP_REASON_LIMIT = 500;

    /** 追加下一句时用的分隔符（与网关失败消息里"；日志尾部="那一段同一口径）。 */
    private static final String SEPARATOR = "；";

    /**
     * 卡死阈值里那份<b>乘法因子</b>（Ruling 48）。两项分开算，各自的活儿不同：
     * <ul>
     *   <li><b>预算</b>（{@code SandboxLifecycle.startingBudgetSeconds}）= 一次建立里
     *       {@code waitReady} 的最坏墙上时间：就绪超时（默认 120 秒）+ ready 之后的收敛窗口与一轮在途请求
     *       （默认 15 + 5 秒）= 140 秒；</li>
     *   <li><b>这份因子</b>盖的是 {@code createPod} <b>自己</b>的墙上时间——镜像排队、API Server 往返、
     *       客户端建连接，这些都不在预算里，而扫描比的却是 {@code create_time}（{@code reserve()}
     *       插行那一刻就开始计时）。只给 1 × 预算时，一次慢而合法的建立会在另一条线程还在等 /healthz
     *       的时候被删掉 Pod、收成 FAILED。</li>
     * </ul>
     * 取 2 而不是换成一个写死的分钟数：默认阈值 ≈280 秒，既不误杀慢建立（真卡死的行最多也比 140 秒
     * 多等 140 秒才被收），又比计划正文那个 10 分钟早 8 分 20 秒还额度。
     */
    private static final int STUCK_BUDGET_MULTIPLIER = 2;

    private final SandboxMapper sandboxMapper;

    private final SandboxGateway gateway;

    private final K8sClusterReader clusterReader;

    private final SandboxProperties properties;

    /**
     * @param sandboxMapper 账本（四类扫描与终态写都在这儿）
     * @param gateway       删 Pod 与对账
     * @param clusterReader 按 conn_code 还原集群行（读不到时这一行只记账本不碰集群）
     * @param properties    建 Pod 的耐心（{@code podReadyTimeoutSeconds}）从这儿来
     */
    public SandboxReaper(SandboxMapper sandboxMapper, SandboxGateway gateway,
                         K8sClusterReader clusterReader, SandboxProperties properties) {
        this.sandboxMapper = sandboxMapper;
        this.gateway = gateway;
        this.clusterReader = clusterReader;
        this.properties = properties;
    }

    /**
     * 一轮扫描：四类各一轮，顺序是"正在停 → 过期 → 卡住 → 对账"。
     *
     * <p>RELEASING 排第一不是为了快，而是为了<b>不让过期那一轮拿一份先取好的旧结果把它写成 LOST</b>：
     * 一行 RELEASING 同时也在 TTL 之外时，先按 RELEASED 收口才能留住那一行原来的停止原因
     * （{@link #settleReleasing}），而 {@code markTerminal} 收 {@code active_flag = 1}，
     * 后一类再动同一行时落 0 行、不会覆盖。
     *
     * <p>间隔见 {@code palink.sandbox.reaper-interval-ms}（首轮与两轮之间共用这一个旋钮，
     * 与 Task 9 停轮询用的是同一种停法：门控测试上下文把它推到一小时）。
     * 阈值本身不加配置项，只在 {@link #stuckThresholdSeconds()} 一处算。
     */
    @Scheduled(fixedDelayString = "${palink.sandbox.reaper-interval-ms:60000}",
        initialDelayString = "${palink.sandbox.reaper-interval-ms:60000}")
    public void sweep() {
        long stuckThresholdSeconds = stuckThresholdSeconds();
        forEachRow(rows("正在停", sandboxMapper::selectReleasing), this::settleReleasing);
        forEachRow(rows("过期", sandboxMapper::selectExpired),
            sandbox -> settle(sandbox, SandboxStates.LOST, "超时未回收（expires_at 已过）"));
        forEachRow(rows("卡住", () -> sandboxMapper.selectStuck(stuckThresholdSeconds)), sandbox -> settle(sandbox,
            SandboxStates.FAILED, sandbox.getState() + " 卡死超过 " + stuckThresholdSeconds + " 秒，Pod 没能起来"));
        forEachRow(rows("对账", sandboxMapper::selectActiveRunning), sandbox -> {
            if (isGone(sandbox)) {
                settle(sandbox, SandboxStates.LOST, "账上 RUNNING 但 Pod 已不在集群里（驱逐/OOMKilled/被删），pod_uid="
                    + sandbox.getPodUid());
            }
        });
    }

    /**
     * 判"卡住"的阈值：<b>{@code STUCK_BUDGET_MULTIPLIER} × 一次建立的最坏墙上时间</b>，秒。
     *
     * <p>只在这一处算（Ruling 48），SQL 那边只是把结果当作参数收下去（{@code INTERVAL ? SECOND}）：
     * 两项的来路不同（预算来自 Task 13，因子是"createPod 自己的墙上时间"这一条事实），
     * 分散两处迟早会对不上。
     *
     * @return 默认配置下是 2 × 140 = 280 秒
     */
    private long stuckThresholdSeconds() {
        // 数值不在本类里抄一份，理由同复核 M5：网关调大收敛窗口而这里没跟着动时，
        // 回收器会在还在等 /healthz 的那一轮把行收掉
        return STUCK_BUDGET_MULTIPLIER * SandboxLifecycle.startingBudgetSeconds(properties);
    }

    /**
     * 收掉一行：删 Pod + 标终态。删除失败（含"集群整个读不到"）把原因并进 stop_reason，
     * <b>但不改判</b>——那一行仍然进终态。
     *
     * <p>选的边：放额度走，而不是等一个可能永远读不通的集群。留一条非终态行会让这个 Agent 以后每次
     * {@code acquire} 都撞上 {@code uk_agent_active}；而漏掉的容器带着 {@code activeDeadlineSeconds}
     * （= 档位的 1800 秒），K8s 自己会收。
     *
     * @param sandbox 非终态行
     * @param to      终态（LOST / FAILED）
     * @param reason  这一类的原因，追加到行里原有那句之后
     */
    private void settle(Sandbox sandbox, String to, String reason) {
        String finalReason = reason;
        K8sCluster cluster;
        try {
            cluster = clusterReader.require(sandbox.getConnCode());
        }
        catch (Throwable ex) {
            // 连集群行都读不到（被登记面删了 / 库抖一下）：没有句柄也没有凭据，删不了，但行照样收
            cluster = null;
            finalReason = reason + SEPARATOR + "集群 " + sandbox.getConnCode() + " 读不到，Pod 没能删掉（"
                + describe(ex) + "），由 activeDeadlineSeconds 兜底";
            log.warn("回收器读不到集群 {}，只能不删 Pod 直接收口 id={} pod={}",
                sandbox.getConnCode(), sandbox.getId(), sandbox.getPodName(), ex);
        }
        if (cluster != null) {
            try {
                gateway.deletePod(cluster, handle(sandbox));
            }
            catch (Throwable ex) {
                // RuntimeException 与 Error 都接（NoClassDefFoundError 会落在反序列化那一侧）：
                // 这一行不因为一次删除失败而留在非终态里
                finalReason = reason + SEPARATOR + "删 Pod 失败：" + describe(ex);
                log.warn("回收器删 Pod 失败 id={}", sandbox.getId(), ex);
            }
        }
        markTerminal(sandbox, to, finalReason);
    }

    /**
     * RELEASING 行的收口：终态是 RELEASED，且原来的 stop_reason 必须留住。
     *
     * <p>这一档是"停"而不是"建失败"，写 FAILED 会把 spec §6 的语义搞混（§6 的 FAILED 只属于建 Pod
     * 那一档）。而 Task 13 已经把有用那句话写进去了（"建沙盒失败：…日志尾部=…"或调用方的停止原因），
     * 回收器只能<b>追加</b>自己的结论，不能覆盖。
     *
     * <p>删除是否成功决定终态：删成功、或删失败但对账确认 Pod 已经没了 → RELEASED；
     * 删失败且 Pod 仍在（多半是集群连不上）→ 本轮不收，下一轮再来。不收的时候什么都不写，
     * 这条行的 TTL 还在，最坏由 {@link SandboxMapper#selectExpired()} 那一轮收成 LOST。
     *
     * <p><b>RELEASING 能停留多久：上限就是 {@code expires_at}（档位的 1800 秒），刻意不是
     * {@code startingBudgetSeconds()}</b>（Ruling 47；Task 13 交给本任务的第②件据此作废）。
     * 那个 140 秒说的是<b>建</b>一个沙盒的最坏墙上时间，把它拿来当<b>停</b>的上限是类别错误：
     * {@code deletePod} 要等集群自己的超时，一次慢而正常的 {@code release()} 完全可能越过它，
     * 到点直接 {@code markTerminal(LOST)} 就会把一个"正在好好收尾"的沙盒判成丢失——
     * 而 LOST 之后没有任何东西能把那个容器再对上号。代价说清：整个集群连不通时，这一行会占着
     * 那个 Agent 的 1:1 额度直到 TTL 为止。这是"宁可占着额度，也不把好好跑着的沙盒判死"这一条
     * 既定取向（本类注释里那三处选边）的必然结果；真要压短它需要一个"进入 RELEASING 的时刻"列，
     * 那是 schema 决定，不在本层顺手改。集群行被整个删掉时也是同一档：对账问不出答复，
     * 于是等到 TTL，由过期那一轮带着"集群读不到"收口。
     *
     * @param sandbox RELEASING 行
     */
    private void settleReleasing(Sandbox sandbox) {
        String deleteFailure;
        try {
            gateway.deletePod(clusterReader.require(sandbox.getConnCode()), handle(sandbox));
            deleteFailure = null;
        }
        catch (Throwable ex) {
            deleteFailure = describe(ex);
            log.warn("回收器删正在停的 Pod 失败 id={} pod={}", sandbox.getId(), sandbox.getPodName(), ex);
        }
        if (deleteFailure != null && !isGone(sandbox)) {
            // 删不掉而对账又说 Pod 还在：此刻写 RELEASED 是撒谎（容器还在吃节点），
            // 写 LOST 又可能被"集群恢复"打脸。什么都不写，下一轮再来（选的边：不多写一句假话）。
            log.warn("RELEASING 行删不掉而 Pod 仍在（多半是集群连不上），本轮不收 id={} pod={}",
                sandbox.getId(), sandbox.getPodName());
            return;
        }
        markTerminal(sandbox, SandboxStates.RELEASED, deleteFailure == null
            ? "兜底回收：正在停的行已收口，Pod 已删"
            : "兜底回收：删除没回话（" + deleteFailure + "），对账确认 Pod 已不在集群里");
    }

    /**
     * 打上终态，并把行里<b>原有</b>那句 stop_reason 留在开头（只追加，不改写）。
     *
     * <p>为什么要留住：那一列此时装着 Task 13 写的"建沙盒失败：…；日志尾部=…"或调用方给的停止原因，
     * 而 spec §6 点名的证据就是那一段日志尾部。回收器把自己那句接在后面，
     * 预算不够时<b>不追加</b>（见 {@link #preserve}）——原话被截掉是不可恢复的信息损失，
     * 而自己这句在成功那条 INFO 里还有一份。
     *
     * <p>{@code markTerminal} 落 0 行是"这一行已经不归回收器管"（并发另一方或上一轮已收），
     * 不当错误处理：SQL 的 {@code active_flag = 1} 保证终态与 {@code released_at} 不会被写第二次。
     *
     * @param sandbox 行
     * @param to      终态
     * @param reason  回收器这一轮的结论
     */
    private void markTerminal(Sandbox sandbox, String to, String reason) {
        String stored = preserve(sandbox, reason);
        int settled;
        try {
            settled = sandboxMapper.markTerminal(sandbox.getId(), to, stored);
        }
        catch (Throwable ex) {
            // 写不进去就是"这个 Agent 还被这一行占着"，只有下一轮能救，所以是 ERROR 不是 warn
            log.error("沙盒终态写不进去 id={}，这个 Agent 的 1:1 额度还被它占着，下一轮再试", sandbox.getId(), ex);
            return;
        }
        if (settled == 0) {
            log.warn("沙盒 {} 的 markTerminal 影响 0 行：这一行已经不在非终态里（并发的另一方或上一轮收的），"
                + "回收器不重复收尾", sandbox.getId());
            return;
        }
        log.info("沙盒回收 id={} agent={} -> {}（{}）", sandbox.getId(), sandbox.getAgentId(), to, stored);
    }

    /**
     * "账上 RUNNING 而集群里没了"的判据。
     *
     * <p>读不到集群时返回 <b>false</b>（不判丢失）：那一档会把好好跑着的沙盒收成 LOST，
     * 而一旦 LOST 就没有任何东西能把那个还在跑的容器对上号。代价只是这一行多留一轮，
     * 最坏由 {@code expires_at} 兜住——两侧相比，误杀更贵。
     *
     * @param sandbox 行
     * @return 我们那一个 Pod 是否已经确认不在集群里了
     */
    private boolean isGone(Sandbox sandbox) {
        try {
            return gateway.podGone(clusterReader.require(sandbox.getConnCode()), handle(sandbox));
        }
        catch (Throwable ex) {
            // 集群读不到时**不**判丢失：那会把好好跑着的沙盒收成 LOST
            log.warn("对账读不到集群 {}，本轮跳过 id={}", sandbox.getConnCode(), sandbox.getId(), ex);
            return false;
        }
    }

    /**
     * 逐行处理，每行一个 try。
     *
     * <p>{@code catch} 的是 {@code Throwable} 而不是 {@code RuntimeException}：这一层是兜底，
     * 一次 {@code NoClassDefFoundError}（本计划已在 Task 12/13 见过它的真实形态）不许把整轮扫描带走——
     * 那等于其余所有 Agent 的额度这一轮都没人还。
     *
     * @param rows   这一类的行
     * @param action 怎么收这一行
     */
    private void forEachRow(List<Sandbox> rows, Consumer<Sandbox> action) {
        for (Sandbox sandbox : rows) {
            try {
                action.accept(sandbox);
            }
            catch (Throwable ex) {
                log.error("回收这一行没走完，下一轮再试 id={}", sandbox == null ? null : sandbox.getId(), ex);
            }
        }
    }

    /**
     * 取一类的行；查询自己失败只让<b>这一类</b>空转，另外三类照扫（同样的逐类隔离理由见 {@link #forEachRow}）。
     *
     * @param what   哪一类（只为把日志说清）
     * @param query  扫描
     * @return 行列表，永不为 null
     */
    private List<Sandbox> rows(String what, Supplier<List<Sandbox>> query) {
        try {
            List<Sandbox> fetched = query.get();
            return fetched == null ? List.of() : fetched;
        }
        catch (Throwable ex) {
            log.error("{}那一类没扫出来，本轮跳过这一类", what, ex);
            return List.of();
        }
    }

    /**
     * 追加而不是改写：原话整个留在前面，回收器那句接在后面；装不下时<b>不追加</b>，也绝不截短别人的证据。
     *
     * <p>为什么要留住：那一列此时装着 Task 13 写的"建沙盒失败：…；日志尾部=…"或调用方给的停止原因，
     * 而 spec §6 点名的证据就是那一段日志尾部——它在<b>句尾</b>，所以任何"按尾截断"都会精准地切掉证据，
     * 而 Task 13 那句自己是留尾写的（复核 M2），长度已经压在预算里。
     *
     * <p>两侧的取舍：原话最多 503 字符（Task 13 的留尾写法），列宽 512，所以"原话不动、最多不追加自己那句"
     * 永远写得进去。回收器那句在 {@code markTerminal} 成功那条 INFO 里也有一份，不算丢。
     *
     * <p>原话是<b>空串</b>时（正常停止留下的那一句，{@code cue_sandbox.sql} 的约定）这里会直接换成回收器
     * 自己那句——这是有意的，理由与"正常停止的权威信号是终态 RELEASED"都在类注释里（Ruling 49）。
     *
     * @param sandbox  行（读它现有的 stop_reason）
     * @param addition 回收器这一轮的结论
     * @return 可以进 {@code stop_reason} 的那句话
     */
    private static String preserve(Sandbox sandbox, String addition) {
        String existing = Objects.toString(sandbox.getStopReason(), "");
        if (existing.isBlank()) {
            return StrUtil.maxLength(addition, STOP_REASON_LIMIT);
        }
        if (existing.length() + SEPARATOR.length() + addition.length() <= STOP_REASON_LIMIT) {
            return existing + SEPARATOR + addition;
        }
        // 预算不够就只写原话。宁可看不见"兜底回收"这四个字，也不把 spec §6 要点名的那段日志切掉
        return existing;
    }

    private SandboxHandle handle(Sandbox sandbox) {
        return new SandboxHandle(sandbox.getNamespace(), sandbox.getPodName(), sandbox.getPodUid());
    }

    /**
     * 把异常说成一句人话：message 为空（{@code NullPointerException}、裸 {@code IOException} 常这样）时
     * 退回类名，否则那一列里只会留下"删 Pod 失败："后面一片空白。
     *
     * @param ex 异常
     * @return 消息或类名
     */
    private static String describe(Throwable ex) {
        String message = ex.getMessage();
        return message == null || message.isBlank() ? ex.getClass().getSimpleName() : message;
    }
}
