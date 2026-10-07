package com.virtheart.palink;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

// 缺主密钥必须拒绝启动是刻意的 fail-fast；本条测试只验"上下文能装起来"，故自带一把合成密钥（base64 解出 32 字节零），不依赖任何人的 .env
@SpringBootTest(properties = "palink.sandbox.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
class PalinkApplicationTests {

    @Test
    void contextLoads() {
    }

}
