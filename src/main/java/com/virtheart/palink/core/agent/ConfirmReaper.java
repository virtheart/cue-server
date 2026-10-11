package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 30 分钟没人表过态的授权卡：作废掉（账本翻 {@code EXPIRED} + 卡片置灰）。
 *
 * <p><b>为什么"入队前作废"不够，还要这一条</b>：那条只在"他下次说话"时才跑，而用户直接走了就再也没有
 * 下一次——那张卡会永远挂着"待确认"，账上那条 {@code PENDING} 也永远没人应答。入队前作废管正确性，
 * 这一条管收场，缺一条就是留一个洞。
 *
 * <p>形状照 {@code SandboxReaper}：一行失败不影响其余行（逐行 try），作废动作的本体全部在
 * {@link ConfirmService#expireRow} 里，本类只负责"问出到点的行、逐行叫一次、最后留一行汇总"。
 * 与沙盒那一条<b>不同</b>的是这里不接 {@code Error}：那层要接是因为 K8s 客户端反序列化会抛
 * {@code NoClassDefFoundError}（<b>沙盒计划</b>的 Task 12/13 见过它的真实形态，见 {@code SandboxReaper} 的注释；
 * 本计划的 12/13 是端上两张卡，与这句无关），这一层只走 MyBatis 与 Mongo 驱动，
 * 失败形态都是未检查异常。
 *
 * <p><b>多实例并发扫同一行是允许的</b>：{@link PendingConfirmMapper#toTerminal} 是带
 * {@code status = 'PENDING'} 前置条件的 CAS，落 0 行的那一边整条跳过，所以两个实例同时到点
 * 也只有一边改卡片、推事件。不加分布式锁、不加 {@code LIMIT}（少收一行就等于那张卡多挂一轮）。
 *
 * <p>阈值用 Java 侧的 {@code LocalDateTime.now()} 传进查询，不在 SQL 里写 {@code NOW(3)}：
 * {@code expires_at} 是同一个时钟写进去的（{@link ConfirmService#openCard}），读和写必须同源，
 * 理由与时区那套配置的来龙去脉写在 {@link PendingConfirmMapper#selectExpiredPending} 上。
 *
 * <p><b>只作废扫到的那几行，绝不按会话整组收</b>（{@link ConfirmService#expireRow}，不是
 * {@link ConfirmService#expireStale}）。这一句在 Task 10 第 1 轮之前是反的——那时这里写的是"同批挂起的
 * 几张卡 {@code expires_at} 只差几秒，所以整组收影响有界"，<b>那个前提是假的</b>：同一会话里并存的两张
 * {@code PENDING} 可以差着十分钟，而两条路径都可达——①恢复回合不经过入队前那个钩子，答一张卡时框架把
 * 没答的兄弟卡重新挂起（复用老行、老的 {@code expires_at}），同一次恢复里模型还能再挂一张<b>新</b>卡
 * （{@code expires_at = now+30min}），到 30 分钟那一扫就把新卡提前 10 分钟置灰；②入队前那一问读 PENDING
 * 与在跑那一轮写 PENDING 之间有读-后-做的窗口，那一场后来插进去的行同样会被下一次扫描连带收掉。
 * 提前置灰的代价不可恢复：按本任务的裁定作废<b>不入队</b>，那张卡既不会被执行也不会有人替它答。
 * "答一张卡是否该把整批一起答掉"是多卡语义里控制器另行 measured 的问题（Task 11），本类不预设答案。
 *
 * <p>间隔见 {@code palink.confirm.reaper-interval-ms}（首轮与两轮之间共用同一个旋钮，
 * 与 {@code SandboxReaper} 那一条同形）。卡本身的时限不是这里，是 {@link ConfirmPolicy#TTL_MINUTES}。
 */
@Slf4j
@Component
public class ConfirmReaper {

    private final PendingConfirmMapper pendingMapper;

    private final ConfirmService confirmService;

    /**
     * @param pendingMapper  账本：到点这一问从这里出
     * @param confirmService 作废动作的本体（{@link ConfirmService#expireRow}：翻账本 + 置灰卡片，不入队）
     */
    public ConfirmReaper(PendingConfirmMapper pendingMapper, ConfirmService confirmService) {
        this.pendingMapper = pendingMapper;
        this.confirmService = confirmService;
    }

    /**
     * 一轮扫描：把 {@link PendingConfirmMapper#selectExpiredPending} 扫到的<b>那几行</b>逐行作废，
     * 最后留一行汇总 INFO。
     *
     * <p>逐行而不是按会话整组：整组收会连带作废同会话里还没到点的卡，两种可达形状写在类注释里。
     * 同一会话里有两行同时到点就是两次逐行动作——这是正确的次数，不省：每一行都要自己的那次 CAS，
     * 因为"这张卡该不该置灰"取决于<b>这一行</b>有没有被谁抢先表态，合批的
     * {@code WHERE id IN (...)} 只会告诉你"翻了 k 行"而说不出是哪 k 行，那时改卡就成了猜。
     *
     * <p>逐行 try：一行失败（含 Mongo 那两趟抖动）只让那一行空转，其余照旧。已翻成 EXPIRED 的行
     * 下一轮不会被 {@code selectExpiredPending} 再看见，所以重试的单位是"剩下的行"，不是整组。
     *
     * <p>空轮不出声：这个旋钮默认一分钟一轮，每次 sweep 都写一行就是刷屏；{@code 0} 行时没有任何
     * 状态变化，也就没有"稀有后台状态变化要看得见"那件事要报。
     */
    @Scheduled(fixedDelayString = "${palink.confirm.reaper-interval-ms:60000}",
        initialDelayString = "${palink.confirm.reaper-interval-ms:60000}")
    public void sweep() {
        List<PendingConfirm> due = pendingMapper.selectExpiredPending(LocalDateTime.now());
        if (due.isEmpty()) {
            return;
        }
        int expired = 0;
        int failed = 0;
        Set<String> conversations = new HashSet<>();
        for (PendingConfirm row : due) {
            conversations.add(row.getConversationId());
            try {
                if (confirmService.expireRow(row)) {
                    expired++;
                }
            }
            catch (RuntimeException ex) {
                failed++;
                // "下一轮再试"只对这几种情形成立：这一行一行都没翻动、或那一行的读本身失败。
                // expireRow 是逐行 CAS，已经翻成 EXPIRED 的行下一轮不会再被 selectExpiredPending 看见，
                // 所以这一句绝不能读成"卡片迟早会被置灰"——没置灰的那张就是最后一张，
                // 它留在端上的样子由 ConfirmService#expireRow 那行 INFO 说清。
                log.warn("作废未决授权失败 id={} conversation={}，本轮跳过这一行",
                    row.getId(), row.getConversationId(), ex);
            }
        }
        // 一条汇总，不是每行一条：这仓的习惯是"稀有的后台状态变化要看得见"，
        // 而"我的卡怎么自己变灰了"在服务端必须查得到是谁干的、这一轮还有几张一起。
        log.info("未决授权回收：本轮扫到 {} 行到期未决、覆盖 {} 条会话，作废 {} 行，失败 {} 行"
            + "（作废不入队，卡片只置灰）", due.size(), conversations.size(), expired, failed);
    }
}
