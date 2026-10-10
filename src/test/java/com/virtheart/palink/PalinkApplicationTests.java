package com.virtheart.palink;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

// 缺主密钥必须拒绝启动是刻意的 fail-fast；本条测试只验"上下文能装起来"，故自带一把合成密钥（base64 解出 32 字节零），不依赖任何人的 .env
// 顺带把领取轮询的首轮推到一天：@SpringBootTest 的上下文里调度线程是真的在跑的（实测 scheduling-1 会去起连接池），
// 不管住它，每次跑测试都会对开发库的 cue_task 做锁定读与 UPDATE —— 这条测试的职责是"接得上"，不是"真领一条任务"。
// 领取行为由 TaskPollerTest 验（同步分支，不碰库）。
// 回收器（Task 14）是这一支计划里第二条 @Scheduled，同一个口径一起管住：那条扫描会读 cue_sandbox 并删 Pod，
// 而它连的集群就是 .env 里那个，一轮就能把真实用户的沙盒删掉。键名与值由 TaskPollerSchedulingTest 对账。
// 未决授权回收器（Task 10）是第三条，同样管住：一轮扫描会把库里过期仍 PENDING 的授权翻成 EXPIRED 并改写卡片消息，
// 而本类的职责仍然只是"上下文接得上"。
@SpringBootTest(properties = {
    "palink.sandbox.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
    "palink.sandbox.poll-initial-delay-ms=86400000",
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    "palink.confirm.reaper-interval-ms=3600000"
})
class PalinkApplicationTests {

    @Value("${palink.time-zone}")
    private String configuredZone;

    @Test
    void contextLoads() {
    }

    /**
     * 时区 Initializer 注册在 {@code META-INF/spring.factories} 上，{@code main()} 与
     * {@code @SpringBootTest} 吃同一份——这条断言就是"@SpringBootTest 那一半也吃到了"的证据。
     * 断言对象是配置值而不是字面量 {@code Asia/Shanghai}：改了配置还断言旧区，才是要防的漂移。
     */
    @Test
    void JVM默认时区跟配置走() {
        assertThat(TimeZone.getDefault().getID()).isEqualTo(configuredZone);
    }

}
