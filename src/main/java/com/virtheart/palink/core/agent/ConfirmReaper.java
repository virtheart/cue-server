package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 30 分钟没人表过态的授权卡：作废掉（账本翻 {@code EXPIRED} + 卡片置灰）。
 *
 * <p><b>为什么"入队前作废"不够，还要这一条</b>：那条只在"他下次说话"时才跑，而用户直接走了就再也没有
 * 下一次——那张卡会永远挂着"待确认"，账上那条 {@code PENDING} 也永远没人应答。入队前作废管正确性，
 * 这一条管收场，缺一条就是留一个洞。
 *
 * <p>形状照 {@code SandboxReaper}：一组失败不影响其余组（逐组 try），作废动作全部在
 * {@link ConfirmService#expireStale} 里，本类只负责"问出过期的行、按 (会话, 归属人) 各叫一次"。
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
 * <p>叫的是"<b>这条会话</b>的未决都作废"，不是"只有过期那一条"：一个会话里同批挂起的几张卡，
 * {@code expires_at} 只差几秒（同一轮 {@code openCard} 逐个写的），所以实际影响有界。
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
     * @param pendingMapper  账本：过期扫描这一问从这里出
     * @param confirmService 作废动作的本体（翻账本 + 置灰卡片，不入队）
     */
    public ConfirmReaper(PendingConfirmMapper pendingMapper, ConfirmService confirmService) {
        this.pendingMapper = pendingMapper;
        this.confirmService = confirmService;
    }

    /**
     * 一轮扫描：把到点仍未决的行按 {@code (conversationId, userId)} 各叫一次作废。
     *
     * <p>同一组里多条过期会叫多次，这是有意的省事而不是漏：第二次进去时那一组的 {@code PENDING}
     * 已经被第一次翻光，{@link ConfirmService#expireStale} 直接返回 0，不产生任何写。
     */
    @Scheduled(fixedDelayString = "${palink.confirm.reaper-interval-ms:60000}",
        initialDelayString = "${palink.confirm.reaper-interval-ms:60000}")
    public void sweep() {
        List<PendingConfirm> expired = pendingMapper.selectExpiredPending(LocalDateTime.now());
        for (PendingConfirm row : expired) {
            try {
                confirmService.expireStale(row.getConversationId(), row.getUserId());
            }
            catch (RuntimeException ex) {
                // "下一轮再试"只对这几种情形成立：查询之后那一组一行都没翻动、或那一组的读本身失败。
                // expireStale 是逐行 CAS，已经翻成 EXPIRED 的行下一轮不会再被 selectExpiredPending 看见，
                // 所以这一句绝不能读成"卡片迟早会被置灰"——没置灰的那张就是最后一张，
                // 它留在端上的样子由 ConfirmService#expireStale 那行 INFO 说清。
                log.warn("作废未决授权失败 id={} conversation={}，本轮跳过这一组",
                    row.getId(), row.getConversationId(), ex);
            }
        }
    }
}
