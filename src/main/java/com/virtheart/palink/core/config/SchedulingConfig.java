package com.virtheart.palink.core.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 打开 Spring 定时任务——两处调度都必须被调度到。
 *
 * <p>一处是任务领取轮询（{@code TaskPoller}，spec §4，Task 9 落地）：排队串行靠它把 QUEUED 变 RUNNING；
 * 另一处是兜底回收（Task 14，spec §3.3）：Agent 线程崩了不会走 finally，这是唯一防线。
 * 两者都会写成幂等的单行 SQL，多实例同时跑也不会做出两个沙盒——1:1 由唯一键守住。
 *
 * <p>Boot 默认的调度器只有 1 个线程，两条 {@code @Scheduled} 会互相饿死（回收器一次 K8s 调用要占着线程几秒），
 * 所以 {@code application.yaml} 里设了 {@code spring.task.scheduling.pool.size}。
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
