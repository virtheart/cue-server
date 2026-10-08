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
 * <p>建 Pod 失败/超时<b>不换集群重试</b>：一次超时可能在两个集群各留下一个容器，
 * 而我们没有任何办法把它们对上号。
 *
 * <p><b>这一层对外只有两种结局</b>：交出一条 RUNNING 的沙盒，或者抛出
 * {@link SandboxUnavailableException}。抛出去之前，插过的那一行一定被打上 FAILED——
 * 这不是收尾的礼节而是 {@code uk_agent_active} 本身：一条非终态行留着，这个 Agent 以后每次
 * {@code acquire} 都会撞上"已经有一条活沙盒"，而那行没人负责收（{@link #settleFailed} 里连
 * {@code markTerminal} 自己失败都要单独记一条 ERROR，因为它意味着这个 Agent 被卡死了）。
 *
 * <p><b>状态迁移全部走带前置条件的 {@code transition(id, from, to, …)}</b>，返回 0 就是
 * "被并发改走了"（回收器或另一个请求），当场不接管。{@code renewExpiresAt} 与
 * {@code markTerminal} 收的都是 {@code active_flag = 1}，返回值同样是"这行还归我管吗"。
 * 这一层不加分布式锁：真正的仲裁者是数据库那一条唯一键。
 *
 * <p><b>执行面不改档</b>：{@code exec}/{@code readFile} 等一律原样抛出网关的那两档异常——
 * 4xx（{@link SandboxInstructionException}）是这条指令的问题，喂回模型；
 * 5xx/连接级（{@link SandboxUnavailableException}）是这个沙箱的问题。
 * 生命周期在执行路径上<b>不</b>把前者读成沙盒死亡，也不在没对账之前把后者判死：
 * 一个 404 完全可能来自 RBAC 没给 {@code pods/proxy}（表现成"每个沙箱都死了"），
 * 认定"这个 Pod 真没了"是 Task 14 对账的活儿。
 */
@Slf4j
@Component
public class SandboxLifecycle {

    /** {@code cue_sandbox.stop_reason} 是 VARCHAR(512)，留 12 个字符余量（超长由 MySQL 直接拒）。 */
    private static final int STOP_REASON_LIMIT = 500;

    /**
     * waitReady 的秒数之外必须另算的那一段。
     *
     * <p>{@code Fabric8SandboxGateway.waitReady} 的 {@code timeoutSeconds} 只管"等 Pod ready"那一段；
     * ready 之后还有一段 {@code HEALTHZ_WINDOW_SECONDS}（15 秒，按墙钟）的 {@code /healthz} 收敛窗口，
     * 而窗口里最后一轮请求自身还要等 {@code HEALTHZ_WAIT_SECONDS}（5 秒）。
     * 所以一次 STARTING 的墙上时间最坏是"配置值 + 约 20 秒"，<b>不是</b>配置值本身：
     * 这一层的建沙盒预算按这个数说，{@code acquire} 交出去的时间下界也由它定。
     */
    private static final long READY_SLACK_SECONDS = 20L;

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
     * @param agentId 归属 Agent
     * @param userId  归属用户（跨用户拒绝；与 Agent 的归属一致才放行）
     * @param taskId  本次任务，写进行里便于追溯
     * @return RUNNING 状态的沙盒行
     * @throws SandboxUnavailableException 集群不足、镜像架构不合、建 Pod 或等就绪失败、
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
     * 删 Pod 失败不掩盖也不外抛——这个方法跑在调用方的 {@code finally} 里，
     * 从那儿抛出去会把真正失败的原因顶掉；剩下的交给兜底回收器。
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
        String stopReason = truncate(reason);
        int moved = sandboxMapper.transition(sandbox.getId(), sandbox.getState(),
            SandboxStates.RELEASING, stopReason);
        if (moved == 0) {
            // 状态被并发改走（多半是回收器已经把它收成 LOST）。删除与打终态两边都是幂等的，
            // 继续走一遍只会更干净；这里只记一行，让对账能看出这次是"抢输了的那一方"。
            log.warn("沙盒 {} 状态被并发改走（期望 {}），仍按幂等收尾", sandbox.getId(), sandbox.getState());
        }
        sandbox.setState(SandboxStates.RELEASING);
        try {
            gateway.deletePod(clusterOf(sandbox), handle(sandbox));
        }
        catch (RuntimeException ex) {
            log.warn("删 Pod 失败，交给兜底回收 id={} pod={}", sandbox.getId(), sandbox.getPodName(), ex);
        }
        sandboxMapper.markTerminal(sandbox.getId(), SandboxStates.RELEASED, stopReason);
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
        sandboxMapper.updateById(taskIdPatch(existing));
        return existing;
    }

    /** RESERVED → STARTING → RUNNING；任何异常都把行标 FAILED，让 1:1 额度立刻释放。 */
    private Sandbox start(Sandbox sandbox, K8sCluster cluster) {
        SandboxHandle handle = null;
        try {
            requireTransition(sandbox, SandboxStates.RESERVED, SandboxStates.STARTING);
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
            throw new SandboxUnavailableException(settleFailed(sandbox, handle, ex), ex);
        }
        catch (Error ex) {
            // 与 Task 9 的 AgentRunner 同一口径：Error 也必须把行收掉再原样抛出去。
            // 少这一步的话 NoClassDefFoundError 会把行留在 STARTING，而 uk_agent_active 从此卡死这个 Agent
            settleFailed(sandbox, handle, ex);
            throw ex;
        }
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
        return sandbox;
    }

    /**
     * 建沙盒失败的收尾：打 FAILED、把已经建出来的半成品 Pod 删掉、拼出可落 stop_reason 的那句话。
     *
     * <p>顺序是先记账本再删容器：账本才是分配器，早一秒把额度还回去，这个 Agent 就早一秒能重试；
     * 删除失败只影响节点上的实际占用，而那个 Pod 带着 {@code activeDeadlineSeconds}，最终自己会没。
     *
     * @param sandbox 已经插进去的那一行
     * @param handle  已经建出来的 Pod；createPod 就失败时为 null
     * @param ex      失败原因
     * @return 落进 stop_reason 的那句话（也用作抛出异常的消息）
     */
    private String settleFailed(Sandbox sandbox, SandboxHandle handle, Throwable ex) {
        String reason = truncate("建沙盒失败：" + describe(ex));
        try {
            sandboxMapper.markTerminal(sandbox.getId(), SandboxStates.FAILED, reason);
        }
        catch (RuntimeException exWhile) {
            log.error("沙盒 {} 没能打上 FAILED：这一行还留在非终态里占住 uk_agent_active，"
                + "Agent {} 会被卡到兜底回收为止", sandbox.getId(), sandbox.getAgentId(), exWhile);
        }
        sandbox.setState(SandboxStates.FAILED);
        if (handle != null) {
            // 行已经终态就不再计容量，而容器还在吃节点：账上看不见它，只有对账能看见，
            // 所以对账之前先自己收掉。删除本身幂等，失败只记日志。
            try {
                gateway.deletePod(clusterOf(sandbox), handle);
            }
            catch (RuntimeException exWhile) {
                log.warn("半成品 Pod 没删掉，交给兜底回收 id={} pod={}", sandbox.getId(),
                    sandbox.getPodName(), exWhile);
            }
        }
        log.warn("沙盒建立失败 agent={} pod={}", sandbox.getAgentId(), sandbox.getPodName(), ex);
        return reason;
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

    private static String truncate(String text) {
        return StrUtil.maxLength(Objects.toString(text, ""), STOP_REASON_LIMIT);
    }

    /** 集群到集群行的口子：账本只存 conn_code，执行时要还原成整行。 */
    @FunctionalInterface
    public interface ClusterLookup {
        K8sCluster byConnCode(String connCode);
    }
}
