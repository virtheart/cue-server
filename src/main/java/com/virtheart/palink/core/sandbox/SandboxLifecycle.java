package com.virtheart.palink.core.sandbox;

import cn.hutool.core.util.StrUtil;
import com.virtheart.palink.core.k8s.ClusterExhaustedException;
import com.virtheart.palink.core.k8s.ClusterPool;
import com.virtheart.palink.core.sandbox.SandboxGateway.FileContent;
import com.virtheart.palink.core.sandbox.SandboxGateway.FileListing;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.SandboxMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 沙盒的起停与执行入口。工具面（Task 15）只调这里，不碰 K8s 也不碰账本表。
 *
 * <p>顺序按 spec §3.3：<b>查→复用</b>（顺延 expires_at）→ <b>选集群→插 RESERVED</b> →
 * <b>锁外建 Pod</b> → 等就绪 → RUNNING。RESERVED 先落库这一件事很关键：
 * 它是"额度已经计入但 Pod 还没起"的占位，建失败转 FAILED 后额度自然消失。
 *
 * <p>建失败的收尾分<b>两档</b>（Ruling 41：spec §3.3 那句与 §6 那行的并集），判据不是"失败得有多响"
 * 而是<b>这一次调用能不能证明集群里没有 Pod 对象</b>：
 * <ul>
 *   <li>证得出 → {@code FAILED}：客户端根本没建起来（一个字节都没发出去），或 API Server 明确回 4xx
 *       （请求被处理过并被拒了，那就是没有）。额度立刻还回来。</li>
 *   <li>证不出来 → {@code RELEASING}：没有状态码、5xx、连接级、或者压根不是一个
 *       {@code SandboxFailureException}（含 {@code Error}——{@code NoClassDefFoundError}
 *       完全可能落在响应反序列化那一侧，而 Pod 已经建出来了）。这时候打 FAILED 是错的：
 *       FAILED 是终态，会把这一行从 {@code sumActiveUsage} 里摘掉，于是"可能还活着的容器"
 *       在账上彻底看不见，而 Agent 转身就能再订一个沙盒。留下 RELEASING 这一行非终态，
 *       回收器（Task 14）才能按 {@code pod_name} 把它对上号；本层同时尽力删一次
 *       （名字是 {@code reserve()} 在建 Pod 之前写进那一行的，没有句柄也知道删谁）。</li>
 * </ul>
 * <b>这一档的代价必须写在这儿而不是藏起来</b>：RELEASING 行仍然计入集群余量，而
 * {@code reuse} 拒绝交出非 RUNNING 的行——所以那个 Agent 在回收器收掉它之前拿不到沙盒。
 * 这是 spec §3.3 明确接受的窗口（"宁可等一轮，不可账上少一个容器"）。
 *
 * <p>建 Pod 失败/超时<b>不换集群重试</b>：一次超时可能在两个集群各留下一个容器，
 * 而我们没有任何办法把它们对上号。
 *
 * <p><b>这一层对外只有两种结局</b>：交出一条 RUNNING 的沙盒，或者抛出
 * {@link SandboxUnavailableException}（裸的 {@code DataAccessException} 也归到这一档，
 * cause 留在原处）。抛出去之前，插过的那一行一定已经被打上终态、
 * 或在"建 Pod 结果未知"那一档被转成了 {@code RELEASING}——这不是收尾的礼节而是
 * {@code uk_agent_active} 本身：一条没人认领的行留着，这个 Agent 以后每次 {@code acquire}
 * 都会撞上"已经有一条活沙盒"（{@link #settleFailed} 与 {@link #settleReleasing} 里连
 * 写库自己失败都要单独记一条 ERROR，因为那意味着这个 Agent 被卡死了）。
 *
 * <p><b>收尾路径上没有任何一次调用被允许换掉调用方正在抛的那个异常</b>（Ruling 34 定的口径，
 * Ruling 45②、Ruling 51 与 Ruling 56 逐处补齐，<b>并到全类为止</b>）。这条规则管的是所有 best-effort 的
 * 收尾调用——删 Pod、半成品删除、"RELEASING 那一跳"、以及<b>账本那几条守卫式写</b>
 * （{@code transition}、{@code markTerminal}）：这一层里<b>每一处</b> catch 的都是 {@code Throwable}
 * 而不是 {@code RuntimeException}，不留"还剩几处没并进来"这种清单，因为清单一旦被当作规则本身，
 * 下一处新写的守卫就会照着漏掉的那一半长出来。
 * 差别不是形式：清理动作自己抛出 {@code Error}（缺类、{@code ExceptionInInitializerError}，
 * 本计划已在 Task 12/13 见过真实形态）时，{@code catch (RuntimeException)} 放它逃出去，
 * 运维拿到的栈就指向"删除/那一跳/那一条写没成"，而真正坏掉的是创建或等就绪那一段；调用方在 {@code finally} 里
 * 更糟——原始异常被整个替掉。每一处的处置都一样：记一条日志，然后继续收尾。
 * Ruling 56 特别点名那两条<b>账本</b>守卫（{@code release()} 里的 {@code transition} 与
 * {@code markTerminal}）和 {@code settleFailed()} 里的 {@code markTerminal}：只接 {@code RuntimeException}
 * 时 Ruling 40 那句"四条写一个都不许外抛"缺的就是 {@code Error} 那一半。
 *
 * <p><b>状态迁移全部走带前置条件的 {@code transition(id, from, to, …)}</b>，返回 0 就是
 * "被并发改走了"（回收器或另一个请求），当场不接管。{@code renewExpiresAt} 与
 * {@code markTerminal} 收的都是 {@code active_flag = 1}，返回值同样是"这行还归我管吗"——
 * 返回 0 时内存里那份<b>既不许多说成 {@code RELEASED}/{@code FAILED}</b>（收尾的不是我们，
 * 那是句谎话）<b>也不许留在 {@code RUNNING}</b>（{@code requireRunning} 只放行 RUNNING，
 * 留着它就等于让 Task 15 把命令发到一条已经不归我们管的行上）。{@code release} 那一档因此
 * 改成为 {@code RELEASING}：那是我们请求过、而并发的另一方很可能正持有的状态（Ruling 45①）；
 * 建失败那一档保持原状——那个对象本来就交不出去。
 * 这一层不加分布式锁：真正的仲裁者是数据库那一条唯一键。
 *
 * <p><b>执行面不改档</b>：{@code exec}/{@code readFile} 等一律原样抛出网关的那两档异常——
 * 4xx（{@link SandboxInstructionException}）是这条指令的问题，喂回模型；
 * 5xx/连接级（{@link SandboxUnavailableException}）是这个沙箱的问题。
 * 生命周期在执行路径上<b>不</b>把前者读成沙盒死亡，也不在没对账之前把后者判死或重建：
 * 一个 404 完全可能来自 RBAC 没给 {@code pods/proxy}（表现成"每个沙箱都死了"），
 * 认定"这个 Pod 真没了"是 Task 14 对账的活儿。
 */
@Slf4j
@Component
public class SandboxLifecycle {

    /**
     * {@code cue_sandbox.stop_reason} 的写入预算，<b>本包唯一一处</b>（复核采纳的 minor 6：先前
     * {@code SandboxLifecycle} 与 {@code SandboxReaper} 各写了一份 500，两边"装不装得下"的判据
     * 从此可以各改各的）。
     *
     * <p>500 而不是列宽 512（{@code cue_sandbox.sql} 的 {@code VARCHAR(512)}）是留给截断标记的预算：
     * {@link StrUtil#maxLength} 超长时截到 {@code length - 3} 再补三个点的 {@code "..."}，
     * 而 {@link #keepTail} 自己那句用的是一个字符的 {@link #ELLIPSIS}——两条都算进这 500 之后
     * 仍然稳稳留在列宽之内。超出的代价不是截短而是 MySQL 直接拒掉那条写，而那一写正是"把额度还回来"
     * 那一步（{@code uk_agent_active}），不能让它失败。
     */
    static final int STOP_REASON_LIMIT = 500;

    /** 截断时用来标"中间被切掉了"的那一位；它占预算，所以要先算进 {@link #STOP_REASON_LIMIT}。 */
    private static final String ELLIPSIS = "…";

    /**
     * waitReady 的秒数之外必须另算的那一段。
     *
     * <p>{@code Fabric8SandboxGateway.waitReady} 的 {@code timeoutSeconds} 只管"等 Pod ready"那一段；
     * ready 之后还有一段 {@code HEALTHZ_WINDOW_SECONDS}（按墙钟的 {@code /healthz} 收敛窗口），
     * 而窗口里最后一轮请求自身还要等 {@code HEALTHZ_WAIT_SECONDS}。
     * 所以一次 STARTING 的墙上时间最坏是"配置值 + 那两段之和"，<b>不是</b>配置值本身：
     * 这一层的建沙盒预算按这个数说，{@code acquire} 交出去的时间下界也由它定。
     *
     * <p>这两个常量归网关（同包、package-private），这儿<b>不抄数字</b>：抄成字面量 20 的话，
     * 网关把窗口调大而这里的预算没跟着动，回收器就会在还在等 /healthz 的那一轮把行收成 LOST，
     * 而测试对 TTL 的断言（1800 秒那一档）对两种写法都绿——漂移是静默的（复核 M5）。
     */
    private static final long READY_SLACK_SECONDS =
        Fabric8SandboxGateway.HEALTHZ_WINDOW_SECONDS + Fabric8SandboxGateway.HEALTHZ_WAIT_SECONDS;

    private final SandboxMapper sandboxMapper;

    private final ClusterPool clusterPool;

    private final SandboxGateway gateway;

    private final ImageManifestChecker imageChecker;

    private final SandboxProperties properties;

    private final ClusterLookup clusterLookup;

    /**
     * @param sandboxMapper 账本
     * @param clusterPool   选集群
     * @param gateway       执行与生命周期网关
     * @param imageChecker  镜像多架构准入
     * @param properties    TTL 与超时
     * @param clusterLookup 按 conn_code 还原集群行（测试里传 lambda）
     */
    public SandboxLifecycle(SandboxMapper sandboxMapper, ClusterPool clusterPool, SandboxGateway gateway,
                            ImageManifestChecker imageChecker, SandboxProperties properties,
                            ClusterLookup clusterLookup) {
        this.sandboxMapper = sandboxMapper;
        this.clusterPool = clusterPool;
        this.gateway = gateway;
        this.imageChecker = imageChecker;
        this.properties = properties;
        this.clusterLookup = clusterLookup;
    }

    /**
     * 取本 Agent 的沙盒：有则复用，无则建。
     *
     * <p>对外只有这一档异常：账本写不进去（{@code DataAccessException}）也归到
     * {@link SandboxUnavailableException} 里、cause 原样留住（复核 M6），
     * 因为工具面（Task 15）只 catch {@code SandboxFailureException} 那一族。
     *
     * @param agentId 归属 Agent
     * @param userId  归属用户（跨用户拒绝；与 Agent 的归属一致才放行）
     * @param taskId  本次任务，写进行里便于追溯（Task 7 的队列交下来的，恒为非 null）
     * @return RUNNING 状态的沙盒行
     * @throws SandboxUnavailableException 集群不足、镜像架构不合、建 Pod 或等就绪失败、账本写不进去、
     *                                     或这一行的状态被并发改走（本次不接管）
     */
    public Sandbox acquire(Long agentId, Long userId, Long taskId) {
        Sandbox existing = sandboxMapper.selectActiveByAgent(agentId);
        if (existing != null) {
            return reuse(existing, userId, taskId);
        }
        String image = properties.getImage();
        ImageManifestChecker.Result check = imageChecker.check(image);
        if (!check.allowed()) {
            throw new SandboxUnavailableException(archRefusal(image, check.reason()));
        }
        ClusterPool.Picked picked = pickCluster();
        Sandbox reserved = reserve(agentId, userId, taskId, picked.cluster(), image);
        return start(reserved, picked.cluster());
    }

    /**
     * 只查不建：任务边界要停掉本 Agent 的沙盒时使用。
     *
     * <p>为什么单独一个方法：释放动作不该顺手建出一个沙盒来再停掉。
     *
     * @param agentId 归属 Agent
     * @return 当前非终态沙盒，没有则 null
     */
    public Sandbox currentFor(Long agentId) {
        return sandboxMapper.selectActiveByAgent(agentId);
    }

    /**
     * 顺延回收时刻，并把内存里这份也同步（同一轮里多次 exec 不该用旧时刻判）。
     *
     * <p>这里<b>不</b>因为"顺延没落到行上"而抛：调用它的多半是刚跑完一次 exec 的路径，
     * 命令已经产生了副作用，把沙盒已被回收这件事变成一次执行失败等于把结果丢掉。
     * acquire 的复用路径要的是"能不能交出去"，那里用 {@link #tryRenew} 的返回值。
     *
     * @param sandbox 沙盒行
     */
    public void renew(Sandbox sandbox) {
        if (!tryRenew(sandbox)) {
            log.warn("沙盒 {} 的 expires_at 没顺延成功（行已不在非终态里，state={}），交给回收器",
                sandbox.getId(), sandbox.getState());
        }
    }

    /**
     * 执行一条命令。
     *
     * <p>网关的两档异常都原样出去（见类注释"执行面不改档"），这里不加 catch。
     *
     * @param sandbox        沙盒行（必须 RUNNING）
     * @param command        bash -lc 脚本体
     * @param timeoutSeconds 模型给的超时，null 用配置默认
     * @return 执行结果
     */
    public ExecResult exec(Sandbox sandbox, String command, Long timeoutSeconds) {
        requireRunning(sandbox);
        long timeout = execTimeout(timeoutSeconds);
        ExecResult result = gateway.exec(clusterOf(sandbox), handle(sandbox), command, timeout);
        renew(sandbox);
        return result;
    }

    /**
     * 读工作目录内的一个文件。
     *
     * @param sandbox 沙盒行
     * @param path    工作目录内相对路径
     * @return 内容与"容器侧是否截过"：{@code truncated} 是这段输出是不是全文的唯一权威，不许在这一层丢掉
     */
    public FileContent readFile(Sandbox sandbox, String path) {
        requireRunning(sandbox);
        FileContent content = gateway.readFile(clusterOf(sandbox), handle(sandbox), path);
        renew(sandbox);
        return content;
    }

    /**
     * @param sandbox 沙盒行
     * @param path    相对路径
     * @param content 内容
     */
    public void writeFile(Sandbox sandbox, String path, String content) {
        requireRunning(sandbox);
        gateway.writeFile(clusterOf(sandbox), handle(sandbox), path, content);
        renew(sandbox);
    }

    /**
     * 列目录。
     *
     * @param sandbox 沙盒行
     * @param path    目录，"." 表示工作目录
     * @return 条目与"列表是否被截断"：少了那一位调用方会把"看上去就这些"读成"目录里就这些"
     */
    public FileListing listFiles(Sandbox sandbox, String path) {
        requireRunning(sandbox);
        FileListing listing = gateway.listFiles(clusterOf(sandbox), handle(sandbox), path);
        renew(sandbox);
        return listing;
    }

    /**
     * 停掉沙盒：RELEASING → 删 Pod → RELEASED。成功、失败、超时都走这里（spec §3.3"任务结束即停"）。
     *
     * <p>先打 RELEASING 再删：中途死掉时回收器看见的是"正在停"而不是一条还在跑的行。
     *
     * <p>这个方法跑在调用方的 {@code finally} 里，因此<b>四条写一个都不许外抛</b>（Ruling 40）：
     * {@code transition}、{@code deletePod}、{@code markTerminal} 各自就地 catch 住记日志——
     * 顶掉真正的失败原因比留下一条没收干净的行更糟。三处 catch 的级别都是 {@code Throwable}
     * 而<b>不是</b> {@code RuntimeException}（Ruling 56 补的就是那两条账本守卫缺的 {@code Error} 那一半：
     * 缺类、{@code ExceptionInInitializerError} 从 {@code finally} 里逃出去会整个换掉调用方要抛的那个异常）。
     * 前两条（迁移与删除）失败只记 warn：
     * 库里那一行要么已被并发改走、要么交给回收器收；{@code markTerminal} 失败记 <b>ERROR</b>，
     * 因为那一行此时<b>还留在非终态里占住 {@code uk_agent_active}</b>，只有回收器能放它走。
     *
     * <p>{@code markTerminal} 返回 0 是"这行已经不归我管"（类注释里的读法），此时内存里那份
     * 改成 {@code RELEASING} 而不是 {@code RELEASED}（复核 M4 + Ruling 45①）：Task 15 会拿着这一行
     * 跨调用继续用，而 {@code requireRunning} 读的就是内存状态——说成已释放是替别人认领了收尾，
     * 而留在 {@code RUNNING} 更糟：{@code requireRunning} 只挡非 RUNNING，那一档会把命令一路放进
     * 网关，换来一个本来不该由执行面去解释的 404。两条写都输竞争时（{@code transition} 也落 0 行）
     * 这一句赋值是唯一还在说真话的状态，也因此<b>不</b>回读整行。
     *
     * <p>幂等：已经终态的行直接返回（重复调用、从 finally 再走一次都是常态）；
     * K8s 的 delete 本身对"Pod 本来就不在"不报错，所以这里不先问 {@code podGone}
     * （问了也不会让删除更对，只是多一次可能失败的调用）。
     *
     * @param sandbox 沙盒行
     * @param reason  停止原因，写进 stop_reason
     */
    public void release(Sandbox sandbox, String reason) {
        if (SandboxStates.isTerminal(sandbox.getState())) {
            return;
        }
        String stopReason = truncate(Objects.toString(reason, ""));
        try {
            int moved = sandboxMapper.transition(sandbox.getId(), sandbox.getState(),
                SandboxStates.RELEASING, stopReason);
            if (moved == 0) {
                // 状态被并发改走（多半是回收器已经把它收成 LOST）。删除与打终态两边都是幂等的，
                // 继续走一遍只会更干净；这里只记一行，让对账能看出这次是"抢输了的那一方"。
                log.warn("沙盒 {} 状态被并发改走（期望 {}），仍按幂等收尾", sandbox.getId(), sandbox.getState());
            } else {
                sandbox.setState(SandboxStates.RELEASING);
            }
        }
        catch (Throwable ex) {
            // Ruling 40 + Ruling 56：这一条写失败也不许从调用方的 finally 里逃出去，而且接的级别是
            // Throwable——MyBatis 语句自己炸在类加载上（缺类、ExceptionInInitializerError）时，
            // RuntimeException 那一档放它逃出去，换掉的正是调用方要报的那个原始异常。
            // 没打上 RELEASING 就不要在内存里假装打上了（那一行还是 RUNNING，而回收器照 expires_at 收它，
            // 行为是对的）。
            log.warn("沙盒 {} 没能转成 RELEASING（库里那行仍按 {} 计），仍继续删 Pod", sandbox.getId(),
                sandbox.getState(), ex);
        }
        try {
            gateway.deletePod(clusterOf(sandbox), handle(sandbox));
        }
        catch (Throwable ex) {
            // Ruling 51：这里也只接 RuntimeException 不够。删除是本方法尽力而为的一步，它自己抛出
            // Error（缺类、ExceptionInInitializerError）时从调用方的 finally 里逃出去，
            // 换掉的正是调用方要报的那个原始异常（口径同 Ruling 34/45②，见类注释那条规则）。
            log.warn("删 Pod 失败，交给兜底回收 id={} pod={}", sandbox.getId(), sandbox.getPodName(), ex);
        }
        int settled;
        try {
            settled = sandboxMapper.markTerminal(sandbox.getId(), SandboxStates.RELEASED, stopReason);
        }
        catch (Throwable ex) {
            // Ruling 40 + Ruling 56：这一档是本方法唯一真正糟糕的出口：行还活着、Pod 已经删了（或没删成），
            // 而 uk_agent_active 还被它占着——只有回收器能放这个 Agent 走，所以必须记 ERROR。
            // 接 Throwable 而不是 RuntimeException：这条写逃出去的 Error 会从调用方的 finally 里顶掉原始失败。
            log.error("沙盒 {} 没能打上 RELEASED：这一行还留在非终态里占住 uk_agent_active，"
                + "Agent {} 会被卡到兜底回收为止", sandbox.getId(), sandbox.getAgentId(), ex);
            return;
        }
        if (settled == 0) {
            // 那一行已经被并发的另一方打成终态（多半是回收器），而它的 Pod 刚被我们删过或正被人删。
            // 内存里既不许说成 RELEASED（M4：那是"我收的"这句假话），也不许留在 RUNNING——
            // 留着 RUNNING，Task 15 就会拿着这个对象继续 exec，一路撞进网关换回一个 404；
            // 说成 RELEASING 才是实情（那是我们请求过、而另一方很可能正持有的状态），
            // 由 requireRunning 挡在生命周期层（Ruling 45①）。不回读整行：那多出来的一次查询只在竞争里出现。
            log.warn("沙盒 {} 的 markTerminal 影响 0 行：那一行已经不归本层管（多半已被回收器收走），"
                + "内存里改成 RELEASING 而不是 RELEASED", sandbox.getId());
            sandbox.setState(SandboxStates.RELEASING);
            return;
        }
        sandbox.setState(SandboxStates.RELEASED);
    }

    /**
     * 复用已有的那一行。
     *
     * <p>三道检查一道都不能省：归属（沙盒是 Agent 独占资源，串到别的用户等于把两个 Agent 的
     * 记忆接在同一个文件系统上）、状态（RESERVED/STARTING/RELEASING 都归"正在建/正在停"的那一方，
     * 从中间插进去只会留下一个没人认领的进程）、以及 {@code expires_at} 顺延的返回值
     * （0 表示在我们查与写之间已被改进终态）。
     */
    private Sandbox reuse(Sandbox existing, Long userId, Long taskId) {
        if (!Objects.equals(existing.getUserId(), userId)) {
            throw new SandboxUnavailableException("沙盒 " + existing.getId() + " 属于另一个用户（"
                + existing.getUserId() + "），Agent " + existing.getAgentId() + " 不跨用户复用");
        }
        if (!SandboxStates.RUNNING.equals(existing.getState())) {
            throw new SandboxUnavailableException("沙盒 " + existing.getId() + " 现在是 "
                + existing.getState() + "（正在建或正在停），本次不接管");
        }
        if (!tryRenew(existing)) {
            throw new SandboxUnavailableException("沙盒 " + existing.getId()
                + " 已被并发改走（回收器或另一个请求），本次不复用；请稍后重试");
        }
        existing.setTaskId(taskId);
        try {
            sandboxMapper.updateById(taskIdPatch(existing));
        }
        catch (DataAccessException ex) {
            // 复核 M6：对外说的是"交出 RUNNING 或抛 SandboxUnavailableException"，而这一趟除了状态
            // 还会因为别的写不进去（连接断了、锁等待超时）。裸的 MyBatis/Spring 异常逃出去，
            // 工具面（Task 15）那一句 catch (SandboxFailureException) 就接不住。
            // 行本身好好的（RUNNING、归这个 Agent），只是 task_id 没写上，所以这里【不】markTerminal。
            throw new SandboxUnavailableException("沙盒 " + existing.getId() + " 的 task_id 没能写进账本："
                + ex.getMessage(), ex);
        }
        return existing;
    }

    /**
     * RESERVED → STARTING → RUNNING；任何异常按 Ruling 41 分两档收尾（{@code FAILED} 或 {@code RELEASING}），
     * 1:1 不空转。
     *
     * <p>{@code createSent} 不是多余的布尔：它是"我们有没有可能已经把请求发出去了"这条界线。
     * 界线之前失败（迁移没抢到、补丁写不进）根本还没有 Pod 这回事，一律 FAILED；
     * 界线之后才轮到 {@link #canProvePodAbsent} 判"能不能确定集群里没有那个对象"。
     */
    private Sandbox start(Sandbox sandbox, K8sCluster cluster) {
        SandboxHandle handle = null;
        boolean createSent = false;
        try {
            requireTransition(sandbox, SandboxStates.RESERVED, SandboxStates.STARTING);
            createSent = true;
            handle = gateway.createPod(cluster, sandbox);
            sandbox.setPodUid(handle.podUid());
            // uid 必须落库：对账（Task 14）认出"同名但不是同一个 Pod"靠的就是这一列，
            // 只留在内存里等于把驱逐后重建的沙盒当成原来那个（里面刚装的依赖已经没了）
            sandboxMapper.updateById(podUidPatch(sandbox));
            gateway.waitReady(cluster, handle, properties.getPodReadyTimeoutSeconds());
            requireTransition(sandbox, SandboxStates.STARTING, SandboxStates.RUNNING);
            if (!tryRenew(sandbox)) {
                // CAS 刚成功却顺延不到 expires_at：这一行在写它的这一瞬间已被改成终态
                // （回收器收了、或另一方把它停了）。交出去等于把一个不再归我们管的 Pod 交给调用方，
                // 而下一次 exec 撞上的是一条终态行。
                throw new SandboxUnavailableException("沙盒 " + sandbox.getId() + " 状态被并发改走，本次不接管");
            }
            return sandbox;
        }
        catch (RuntimeException ex) {
            throw new SandboxUnavailableException(settleBuildFailure(sandbox, handle, createSent, ex), ex);
        }
        catch (Error ex) {
            // 与 Task 9 的 AgentRunner 同一口径：Error 也必须把行收掉再原样抛出去。
            // 少这一步的话 NoClassDefFoundError 会把行留在 STARTING，而 uk_agent_active 从此卡死这个 Agent
            settleBuildFailure(sandbox, handle, createSent, ex);
            throw ex;
        }
    }

    /**
     * 建沙盒失败的收尾分派（Ruling 41）：判据是"这一次调用能不能证明集群里没有 Pod 对象"。
     *
     * <p>{@code handle != null} 时 Pod 是<b>确实存在</b>的（createPod 返回过句柄），走 FAILED 并删掉它；
     * {@code handle == null} 而请求可能已经发出去时，只有 {@link #canProvePodAbsent} 为真才敢走 FAILED，
     * 否则走 {@link #settleReleasing} 留下非终态钩子。
     *
     * @param sandbox    已经插进去的那一行
     * @param handle     createPod 交回来的句柄；没交回来时为 null
     * @param createSent 请求有没有可能已经发出去（{@code RESERVED→STARTING} 之后就是 true）
     * @param ex         失败原因
     * @return 落进 stop_reason 的那句话（也用作抛出异常的消息）
     */
    private String settleBuildFailure(Sandbox sandbox, SandboxHandle handle, boolean createSent, Throwable ex) {
        if (createSent && handle == null && !canProvePodAbsent(ex)) {
            return settleReleasing(sandbox, ex);
        }
        return settleFailed(sandbox, handle, ex);
    }

    /**
     * 能不能由这一次调用的返回值断定集群里没有那个 Pod 对象。<b>只有</b>两种能：
     * <ul>
     *   <li>{@link SandboxFailureException.Reason#CLIENT_UNAVAILABLE}：客户端就没建起来，一个字节都没发出去；</li>
     *   <li>API Server 明确回 4xx（{@code httpStatus()} 在 400..499）：请求被处理过并被拒了，
     *       那就是"没有 Pod"（403 RBAC、422 规格不合法都属于这一档）。</li>
     * </ul>
     * 其余一律算未知：没有状态码（{@code NO_HTTP_STATUS}）、5xx（API Server 自己倒了，
     * 它可能已经把对象写进 etcd 才回 503）、连接级失败，以及压根不是 {@code SandboxFailureException}
     * 的东西——含 {@code Error}，因为 {@code NoClassDefFoundError} 完全可能发生在响应反序列化那一侧。
     *
     * <p>判的是结构化字段（{@code reason()}/{@code httpStatus()}），不是消息字串：
     * 网关那句里写不写"422"跟这一趟到底确不确定没有关系。
     */
    private static boolean canProvePodAbsent(Throwable ex) {
        if (!(ex instanceof SandboxFailureException failure)) {
            return false;
        }
        if (failure.reason() == SandboxFailureException.Reason.CLIENT_UNAVAILABLE) {
            return true;
        }
        int status = failure.httpStatus();
        return status >= 400 && status <= 499;
    }

    /**
     * 插一行 RESERVED 占位。
     *
     * <p>podName 用 agentId + 时间短码，保证同 Agent 重建时名字不同（K8s 里同名会撞）。
     *
     * @return 已落库的 RESERVED 行
     */
    private Sandbox reserve(Long agentId, Long userId, Long taskId, K8sCluster cluster, String image) {
        Sandbox sandbox = new Sandbox();
        sandbox.setAgentId(agentId);
        sandbox.setUserId(userId);
        sandbox.setTaskId(taskId);
        sandbox.setConnCode(cluster.getConnCode());
        sandbox.setNamespace(resolveNamespace(cluster));
        sandbox.setPodName("sbx-a" + agentId + "-" + Long.toString(System.currentTimeMillis(), 36));
        sandbox.setPodUid("");
        sandbox.setProfile(SandboxProfile.DEV.name());
        sandbox.setImage(image);
        sandbox.setCpuMillis(SandboxProfile.DEV.cpuMillis());
        sandbox.setMemoryMb(SandboxProfile.DEV.memoryMb());
        sandbox.setState(SandboxStates.RESERVED);
        sandbox.setStopReason("");
        // 建时 TTL = 档位最长存活：它必须明显大于一次建立的最坏耗时（startingBudgetSeconds），
        // 否则回收器会在还在建 Pod 的那一轮里把这条 RESERVED 收成 LOST
        sandbox.setExpiresAt(LocalDateTime.now().plusSeconds(SandboxProfile.DEV.maxLifetimeSeconds()));
        try {
            sandboxMapper.insert(sandbox);
        }
        catch (DuplicateKeyException ex) {
            // 1:1 由 uk_agent_active 钉住：并发的两个 acquire 只有一个插得进。
            // 输的那一方没建过 Pod、也没拥有过行（insert 被拒），所以这里不 markTerminal——
            // 那会把赢的那一方的行打成 FAILED。不换集群重试（类注释），也不重读那一行来复用：
            // 它现在归赢的那一方管，交给调用方稍后再来。
            throw new SandboxUnavailableException("Agent " + agentId + " 的沙盒刚被并发占位，本次不接管", ex);
        }
        catch (DataAccessException ex) {
            // 复核 M6：同一趟写还可能因为别的原因失败（连接断了、值超出列宽）。那一行根本没插进去，
            // 所以这里既不 markTerminal（没有"我们收掉的行"这回事）也不建 Pod，只把异常归到沙箱级，
            // cause 留在原处让日志与 Task 15 的分档都能查到根因。
            throw new SandboxUnavailableException("Agent " + agentId + " 的沙盒占位没能落库：" + ex.getMessage(), ex);
        }
        return sandbox;
    }

    /**
     * "能确定没有 Pod"那一档的收尾（Ruling 41 情形 1/2/4）：打 FAILED、把已经建出来的半成品 Pod 删掉、
     * 拼出可落 stop_reason 的那句话。
     *
     * <p>顺序是先记账本再删容器：账本才是分配器，早一秒把额度还回去，这个 Agent 就早一秒能重试；
     * 删除失败只影响节点上的实际占用，而那个 Pod 带着 {@code activeDeadlineSeconds}，最终自己会没。
     *
     * <p>打上 FAILED 那一步的守卫接 {@code Throwable}（Ruling 56）：MyBatis 的语句完全可能在<b>类加载</b>上炸，
     * 那一档是 {@code Error}，而本方法跑在 {@code start()} 的 {@code catch} 块里——同一个 {@code try} 的另一条
     * {@code catch (Error)} 不会再接管它，让它逃出去就等于把 {@code acquire} 对外唯一那个异常类型换成
     * 一个没人接的（口径同类注释那条全类规则，与 {@code release()} 里那两条账本守卫同一处补齐）。
     *
     * @param sandbox 已经插进去的那一行
     * @param handle  已经建出来的 Pod；createPod 就失败时为 null
     * @param ex      失败原因
     * @return 落进 stop_reason 的那句话（也用作抛出异常的消息）
     */
    private String settleFailed(Sandbox sandbox, SandboxHandle handle, Throwable ex) {
        String reason = buildFailureReason(ex);
        // null 与 0 是两种病：null = 这条语句数据库根本没执行成（连接断了、锁等待超时），
        // 0 = 执行了而没落到那一行（被回收器或并发的另一方改走了）。Ruling 45④：以前抛出也记成 0，
        // 于是每一次连接级故障都被诊断成"竞争"，运维看见"影响 0 行"就不会再去查库连通性。
        Integer settled;
        try {
            settled = sandboxMapper.markTerminal(sandbox.getId(), SandboxStates.FAILED, reason);
        }
        catch (Throwable exWhile) {
            // Ruling 40 + Ruling 56：这里也一样——本层的失败出口不许变成"行还留在非终态里而只有日志能证明
            // 我们试过"。级别必须是 Throwable：这条写炸出的 Error 会顶掉 start() 承诺原样抛出的那个原始失败
            log.error("沙盒 {} 没能打上 FAILED：这一行还留在非终态里占住 uk_agent_active，"
                + "Agent {} 会被卡到兜底回收为止", sandbox.getId(), sandbox.getAgentId(), exWhile);
            settled = null;
        }
        if (settled != null) {
            if (settled == 0) {
                // 库里那一行已经不归本层管，内存里说成 FAILED 是让下一个拿着这行的人信一句假话
                log.warn("沙盒 {} 的 markTerminal 影响 0 行：那一行已经不归本层管（被回收器或并发的另一方改走了），"
                    + "内存里不改成 FAILED", sandbox.getId());
            }
            else {
                sandbox.setState(SandboxStates.FAILED);
            }
        }
        if (handle != null) {
            // 行已经终态就不再计容量，而容器还在吃节点：账上看不见它，只有对账能看见，
            // 所以对账之前先自己收掉。删除本身幂等，失败只记日志。
            try {
                gateway.deletePod(clusterOf(sandbox), handle);
            }
            catch (Throwable exWhile) {
                // Ruling 51：与 settleReleasing 里那两处（那一跳的 guard 与它后面那次删除）同一口径，
                // Ruling 45② 补的是那一次删除。这一档的原始失败是 waitReady/createPod 那一条，
                // 删除侧再炸出一个 Error 时从本方法逃出去就会顶掉它（类注释里那条规则）
                log.warn("半成品 Pod 没删掉，交给兜底回收 id={} pod={}", sandbox.getId(),
                    sandbox.getPodName(), exWhile);
            }
        }
        log.warn("沙盒建立失败 agent={} pod={}", sandbox.getAgentId(), sandbox.getPodName(), ex);
        return reason;
    }

    /**
     * "建 Pod 结果未知"那一档的收尾（Ruling 41 情形 3）：转 {@code RELEASING} 留下非终态钩子，
     * 并按行自己的 {@code namespace}/{@code pod_name} 尽力删一次。
     *
     * <p>为什么不 {@code markTerminal}：FAILED 一打，这一行就从 {@code sumActiveUsage} 里摘掉
     * （{@code active_flag} 变了），而那个容器可能真的还在节点上跑——账上看不见的占用比多等一轮更糟，
     * 因为下一次 {@code acquire} 会照"还有余量"挑同一个集群，于是两条容器挤在同一份额度上。
     *
     * <p>删除为什么还有意义：{@code createPod} 没交出句柄，但 pod 名字是 {@code reserve()} 在建 Pod
     * <b>之前</b>就写进那一行的，K8s 的 delete 按名字幂等——能删掉就把真实占用还回去，删不掉也只记 warn
     * （那一行已经是 RELEASING，回收器按 pod_name 认得它）。
     *
     * <p>用的还是既有那条 {@code transition(id, from, RELEASING, reason)}，不新增 SQL，
     * 但走的是 {@code STARTING→RELEASING} 这一条<b>由 spec §3.3 授权的停档边</b>（Ruling 41）：
     * §3.3 要求"建 Pod 超时标 RELEASING 交回收器对账"，而迁移表里前进链本来是
     * {@code RESERVED→STARTING→RUNNING→RELEASING}——这一跳是从链中间岔进"停"那一档的，
     * 不是既有的前进边（{@code SandboxMapper} 的注释已把这条边一并列出）。
     *
     * @param sandbox 已经插进去的那一行
     * @param ex      失败原因
     * @return 落进 stop_reason 的那句话（也用作抛出异常的消息）
     */
    private String settleReleasing(Sandbox sandbox, Throwable ex) {
        String reason = buildFailureReason(ex);
        try {
            int moved = sandboxMapper.transition(sandbox.getId(), sandbox.getState(),
                SandboxStates.RELEASING, reason);
            if (moved == 0) {
                log.warn("沙盒 {} 没能转成 RELEASING（0 行：那一行已经不归本层管）", sandbox.getId());
            } else {
                sandbox.setState(SandboxStates.RELEASING);
            }
        }
        catch (Throwable exWhile) {
            // 这一档比 FAILED 温和：那一行还留在非终态里，而回收器收的正是非终态行——
            // 它按 expires_at 与 pod_name 就能把这件事对上，只是要等一轮。
            // Ruling 51：这一跳的 guard 从 Ruling 45③ 起才有测试，而它接的级别原先是
            // RuntimeException——语句自己抛出 Error（缺类那一档）时从这里逃出去，
            // 顶掉的是 start() 承诺原样抛出的原始失败（口径同类注释那条规则）。
            log.error("沙盒 {} 没能转成 RELEASING：建 Pod 结果未知而账本又写不进去，"
                + "只能交给兜底回收按 pod_name 对账 id={} pod={}", sandbox.getId(),
                sandbox.getAgentId(), sandbox.getPodName(), exWhile);
        }
        try {
            gateway.deletePod(clusterOf(sandbox), handle(sandbox));
        }
        catch (Throwable exWhile) {
            // Ruling 45②：这里只接 RuntimeException 不够。同一个 NoClassDefFoundError 完全可能在
            // 删除那一侧再来一次，从本方法逃出去就会顶掉 start() 承诺"原样抛出"的那个原始 Error
            // （口径同 Ruling 34）。删除本来就是尽力而为：失败只记日志，行已由上面转成 RELEASING。
            log.warn("按 pod_name 删那个可能存在的半成品 Pod 失败，交给兜底回收 id={} pod={}",
                sandbox.getId(), sandbox.getPodName(), exWhile);
        }
        log.warn("建 Pod 结果未知（证明不了没有 Pod），行留 RELEASING 交对账 agent={} pod={}",
            sandbox.getAgentId(), sandbox.getPodName(), ex);
        return reason;
    }

    /**
     * 建沙盒失败那句 {@code stop_reason}：固定前缀 + <b>留尾</b>的正文（复核 M2）。
     *
     * <p>前缀"建沙盒失败："是这句话的身份（这一列还装着 {@code release} 的正常停止原因），不能跟着被切；
     * 而正文的<b>尾部</b>才是 spec §6 点名要的那段日志——网关两条失败消息都以 {@code ；日志尾部=} 收尾，
     * 整句可以到 ~900 字符，按头截断恰好把那段切掉，留下的全是要了就没用的前半句。
     */
    private static String buildFailureReason(Throwable ex) {
        return keepTail("建沙盒失败：", describe(ex));
    }

    /** 带前置条件的迁移；返回 0 就是被并发改走，当场拒绝接管。 */
    private void requireTransition(Sandbox sandbox, String from, String to) {
        int moved = sandboxMapper.transition(sandbox.getId(), from, to, "");
        if (moved == 0) {
            throw new SandboxUnavailableException("沙盒 " + sandbox.getId() + " 状态被并发改走（期望 "
                + from + "），本次不接管");
        }
        sandbox.setState(to);
    }

    /**
     * @param sandbox 沙盒行
     * @return 顺延是否落在了这一行上（false 表示它已经不在非终态里）
     */
    private boolean tryRenew(Sandbox sandbox) {
        LocalDateTime expiresAt = LocalDateTime.now().plusSeconds(SandboxProfile.DEV.maxLifetimeSeconds());
        int rows = sandboxMapper.renewExpiresAt(sandbox.getId(), expiresAt);
        if (rows == 0) {
            return false;
        }
        sandbox.setExpiresAt(expiresAt);
        return true;
    }

    /** 只有 RUNNING 才允许执行；终态与 STARTING 都不行（后者 Pod 还没就绪）。 */
    private void requireRunning(Sandbox sandbox) {
        if (SandboxStates.isTerminal(sandbox.getState())) {
            throw new SandboxUnavailableException("沙盒 " + sandbox.getId() + " 已终态（"
                + sandbox.getState() + "），不能继续执行");
        }
        if (!SandboxStates.RUNNING.equals(sandbox.getState())) {
            throw new SandboxUnavailableException("沙盒 " + sandbox.getId() + " 还没就绪（"
                + sandbox.getState() + "）");
        }
    }

    /**
     * 选集群并把"池里没有候选"翻成沙箱级失败。
     *
     * <p>{@code ClusterPool.pick} 在没有合格候选时抛的是 {@link ClusterExhaustedException}
     * （Task 6 的 Ruling 23 特意让它带着两种成因），而工具面只认 {@link SandboxFailureException} 这一族。
     * 这里只做一件事：换类型并留住 cause——{@code shortfalls()}/{@code rejections()} 留在原异常上，
     * 谁要分档就 instanceof 去取，不去反解那句拼好的中文。
     */
    private ClusterPool.Picked pickCluster() {
        try {
            return clusterPool.pick(SandboxProfile.DEV);
        }
        catch (ClusterExhaustedException ex) {
            throw new SandboxUnavailableException("没有集群能接这个档位：" + ex.getMessage(), ex);
        }
    }

    /**
     * 架构准入拒绝的那句话。
     *
     * <p>{@link ImageManifestChecker} 的单架构那一档只说"至多一个架构"，<b>不点镜像名</b>
     * （多架构那一档点）；而这一句要原样落进 {@code stop_reason}，不写清是哪个镜像就等于
     * 让运维自己去猜。已经点了名字的不再补一遍——两遍只会把 512 字符的列挤满噪声。
     */
    private static String archRefusal(String image, String reason) {
        String text = StrUtil.isBlank(reason) ? "镜像架构准入未通过（校验没给出原因）" : reason;
        return text.contains(image) ? "架构准入未通过：" + text
            : "架构准入未通过：镜像 " + image + " " + text;
    }

    /**
     * 一次建立在最坏情况下的墙上时间预算，秒。
     *
     * <p>给回收器（Task 14）与运维看的：STARTING 行只有活过这个时间才可能被认定为"建不动了"，
     * 而 {@code acquire} 写进 {@code expires_at} 的 TTL 必须明显大于它（测试钉住这一点）。
     *
     * @param properties 沙盒配置
     * @return {@code podReadyTimeoutSeconds} 加上 ready 之后那段收敛窗口与一次在途请求
     */
    static long startingBudgetSeconds(SandboxProperties properties) {
        return properties.getPodReadyTimeoutSeconds() + READY_SLACK_SECONDS;
    }

    /** exec 超时：模型可以要更短的，不能要更长；null 或非正数走配置默认。 */
    private long execTimeout(Long timeoutSeconds) {
        if (timeoutSeconds == null || timeoutSeconds <= 0) {
            return properties.getExecTimeoutSeconds();
        }
        return Math.min(timeoutSeconds, properties.getExecTimeoutSeconds());
    }

    /** 只带 id 与 taskId 的补丁行：NOT_NULL 策略下非 null 的列才进 SET，别把整行递回去。 */
    private Sandbox taskIdPatch(Sandbox sandbox) {
        Sandbox patch = new Sandbox();
        patch.setId(sandbox.getId());
        patch.setTaskId(sandbox.getTaskId());
        return patch;
    }

    /** 建 Pod 之后只补 pod_uid：状态那一列由 transition 管，补丁行不许顺手带上它。 */
    private Sandbox podUidPatch(Sandbox sandbox) {
        Sandbox patch = new Sandbox();
        patch.setId(sandbox.getId());
        patch.setPodUid(sandbox.getPodUid());
        return patch;
    }

    private K8sCluster clusterOf(Sandbox sandbox) {
        return clusterLookup.byConnCode(sandbox.getConnCode());
    }

    private String resolveNamespace(K8sCluster cluster) {
        return StrUtil.isBlank(cluster.getDefaultNamespace())
            ? properties.getNamespace() : cluster.getDefaultNamespace();
    }

    private SandboxHandle handle(Sandbox sandbox) {
        return new SandboxHandle(sandbox.getNamespace(), sandbox.getPodName(), sandbox.getPodUid());
    }

    /**
     * 失败消息：message 为空时退回 {@code toString()}。
     *
     * <p>与 {@code NodeCapacityReader}/{@code ImageManifestChecker} 同一口径：
     * {@code NullPointerException} 的 message 是字面量 null，只取它就既丢了类型也丢了原因，
     * 而这句话是要落进 stop_reason 给运维看的。
     */
    private static String describe(Throwable ex) {
        return StrUtil.isBlank(ex.getMessage()) ? ex.toString() : ex.getMessage();
    }

    /** 停止原因：这一列只收 500 字符，而调用方给的句子多半是"任务结束"这类短话，按头截够用。 */
    private static String truncate(String text) {
        return StrUtil.maxLength(Objects.toString(text, ""), STOP_REASON_LIMIT);
    }

    /**
     * 留尾截断：固定前缀整个保住，正文按<b>尾部</b>保住（复核 M2）。
     *
     * <p>{@code StrUtil.maxLength} 是留头的，用它截建失败那句话就等于每次都在切掉
     * spec §6 要的那段日志。这里改成"前缀 + 省略号 + 正文最后那一段"，总长仍不超过列宽。
     */
    private static String keepTail(String prefix, String body) {
        String head = Objects.toString(prefix, "");
        String text = head + Objects.toString(body, "");
        if (text.length() <= STOP_REASON_LIMIT) {
            return text;
        }
        int tailBudget = STOP_REASON_LIMIT - head.length() - ELLIPSIS.length();
        if (tailBudget <= 0) {
            return truncate(text);      // 前缀自己就把列占满了：退回留头，至少那句话还在
        }
        return head + ELLIPSIS + body.substring(body.length() - tailBudget);
    }

    /** 集群到集群行的口子：账本只存 conn_code，执行时要还原成整行。 */
    @FunctionalInterface
    public interface ClusterLookup {
        K8sCluster byConnCode(String connCode);
    }
}
