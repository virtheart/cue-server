package com.virtheart.palink.service.impl;

import com.virtheart.palink.core.exception.BizException;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link UsageServiceImpl#fromOf} 的边界口径（纯函数，不碰库、不起上下文）。
 *
 * <p>"今天"是注入的固定日期，不是 {@code LocalDate.now()}：边界若依赖跑测试的墙上时刻，
 * 一天里多数时候测不出来（比如把 7d 写成"此刻减 7×24 小时"，在正午跑也会得到大差不差的一天）。
 * 这里把它钉在零点上——7d 的起点必须是"6 天前的当地零点"，与此刻几点无关。
 *
 * <p>跨月那格是给"月份假设"上的保险：任何"这个月几天"的推演都会在 10-1 这类日子算歪，
 * 而 {@code minusDays} 不关心月长。
 */
class UsageServiceImplTest {

    /** 固定的"今天"：跨月的那格另取 10-01，避免只在月中日期上验。 */
    private static final LocalDate TODAY = LocalDate.of(2026, 10, 9);

    @Test
    void today从今天当地零点起算() {
        assertThat(UsageServiceImpl.fromOf("today", TODAY))
            .isEqualTo(LocalDateTime.of(2026, 10, 9, 0, 0));
    }

    @Test
    void 七日窗口的起点是六天前的当地零点() {
        // 含今天共 7 个自然日：2026-10-09 的窗口从 10-03 00:00 起，到 10-09 24:00 之内的行都算
        assertThat(UsageServiceImpl.fromOf("7d", TODAY))
            .isEqualTo(LocalDateTime.of(2026, 10, 3, 0, 0));
        // 跨月：10-01 的起点落到 09-25 零点，不借着"几月有几天"的任何假设
        assertThat(UsageServiceImpl.fromOf("7d", LocalDate.of(2026, 10, 1)))
            .isEqualTo(LocalDateTime.of(2026, 9, 25, 0, 0));
    }

    @Test
    void all不带时间条件() {
        assertThat(UsageServiceImpl.fromOf("all", TODAY)).isNull();
    }

    @Test
    void 不认识的range当场拒() {
        for (String bad : new String[] {null, "", "TODAY", "7D", "30d"}) {
            assertThatThrownBy(() -> UsageServiceImpl.fromOf(bad, TODAY))
                .as("range=" + bad)
                .isInstanceOf(BizException.class)
                .hasMessageContaining("today/7d/all");
        }
    }
}
