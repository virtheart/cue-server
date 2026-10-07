package com.virtheart.palink;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

// 缺主密钥必须拒绝启动是刻意的 fail-fast；本条测试只验"上下文能装起来"，故自带一把合成密钥（base64 解出 32 字节零），不依赖任何人的 .env
// 顺带把领取轮询的首轮推到一天：@SpringBootTest 的上下文里调度线程是真的在跑的（实测 scheduling-1 会去起连接池），
// 不管住它，每次跑测试都会对开发库的 cue_task 做锁定读与 UPDATE —— 这条测试的职责是"接得上"，不是"真领一条任务"。
// 领取行为由 TaskPollerTest 验（同步分支，不碰库）。
@SpringBootTest(properties = {
    "palink.sandbox.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
    "palink.sandbox.poll-initial-delay-ms=86400000"
})
class PalinkApplicationTests {

    @Test
    void contextLoads() {
    }

}
