package com.virtheart.palink.core.k8s;

import com.virtheart.palink.core.k8s.NodeCapacityReader.Allocatable;
import com.virtheart.palink.mapper.SandboxMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link SandboxUsageQuery#used(String)} 是这条聚合求和唯一的生产入口（ClusterPool 通过
 * {@code UsageProvider} 调它），而它此前一行测试都没有：门控的 {@code SandboxConstraintTest}
 * 打的是 mapper 本身，{@code ClusterPoolTest} 注入的是自己写的 provider——
 * "UsageRow → Allocatable" 这一跳的接线（对调两列、查错集群）没人钉过，这里钉。
 *
 * <p>不测"mapper 返回 null"那条分支：这条 SQL 是没有 {@code GROUP BY} 的聚合，MySQL 恒返回一行
 * （集群里一条非终态沙盒都没有时是 {@code COALESCE} 兜出来的 0/0，真库实测），MyBatis 因此永远
 * 拿得到一个 {@code UsageRow}。给一个走不到的分支加 null 兜底，再多一条测试也只是把假装有兜底
 * 写得更像真的。这里钉的是真前提：那一行两列都非 null，且空集群映射成 {@code Allocatable(0,0)}
 * 而不是 NPE——{@code Allocatable} 收的是 {@code long}，真有 null 就是在这一跳炸的。
 */
class SandboxUsageQueryTest {

    @Test
    void 正常行按列对位映射成Allocatable() {
        SandboxMapper mapper = mock(SandboxMapper.class);
        when(mapper.sumActiveUsage("prod-cluster")).thenReturn(new SandboxMapper.UsageRow(2500L, 3072L));

        Allocatable used = new SandboxUsageQuery(mapper).used("prod-cluster");

        // 两个值故意不同：写成 new Allocatable(3072, 2500)（cpu/memory 对调）这条必须红
        assertThat(used).isEqualTo(new Allocatable(2500L, 3072L));
        verify(mapper).sumActiveUsage("prod-cluster");               // connCode 原样透传，不许查错集群
    }

    @Test
    void 空集群是0而不是NPE() {
        SandboxMapper mapper = mock(SandboxMapper.class);
        when(mapper.sumActiveUsage("idle-cluster")).thenReturn(new SandboxMapper.UsageRow(0L, 0L));

        assertThat(new SandboxUsageQuery(mapper).used("idle-cluster"))
            .as("余量 = 容量 − 已占 里的减数：空集群必须是 0/0，缺行或 NPE 会把整个选池过程带崩")
            .isEqualTo(new Allocatable(0L, 0L));
    }
}
