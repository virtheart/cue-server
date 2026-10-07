package com.virtheart.palink.core.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 打开 Spring 定时任务——为将来的两处调度把开关备好，今天还没有任何 {@code @Scheduled} 方法。
 *
 * <p>两处调度落地后都必须被调度：兜底回收（Agent 线程崩了不会走 finally，这是唯一防线，spec §3.3）
 * 和任务领取（排队串行靠它把 QUEUED 变 RUNNING，spec §4）。两者都会写成幂等的单行 SQL，
 * 多实例同时跑也不会做出两个沙盒——1:1 由唯一键守住。
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
