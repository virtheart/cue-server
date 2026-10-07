package com.virtheart.palink.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 打开 Spring 定时任务。
 *
 * <p>两处必须被调度：兜底回收（Agent 线程崩了不会走 finally，这是唯一防线，spec §3.3）
 * 和任务领取（排队串行靠它把 QUEUED 变 RUNNING，spec §4）。两者都是幂等的单行 SQL，
 * 多实例同时跑也不会做出两个沙盒——1:1 由唯一键守住。
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
