package com.virtheart.palink.core.realtime;

import cn.hutool.json.JSONUtil;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code message.updated} 带**整份新 content**，不带增量字段。
 *
 * <p>为什么不做 patch：端上要做字段合并就得先决定哪些字段可空、谁覆盖谁，而这张卡只有 status
 * 与 fields 两处会变。为两个字段引入一套合并协议，就是在等它哪天合并错。
 *
 * <p>{@code ConfirmService.cardContent(agent, block, status)} 每次都把整张卡重新生成一份
 * （Task 8 的 ALLOWED/DENIED/EXPIRED 三态走的同一条），所以"改哪几个字段"这个问题在这里根本不必回答。
 */
class MessageUpdatedEventTest {

    @Test
    void 信封还是v1加type加data三件() {
        RealtimeEvent event = RealtimeEvent.messageUpdated("c1", "m1", 8L, "AUTHORIZATION",
            "{\"status\":\"ALLOWED\"}", 1_700_000_000_000L);

        assertThat(event.json())
            .startsWith("{\"v\":1,\"type\":\"message.updated\"")
            .contains("\"messageId\":\"m1\"")
            .contains("\"seq\":8");
    }

    @Test
    void 时间是epoch毫秒不是格式化时间() {
        RealtimeEvent event = RealtimeEvent.messageUpdated("c1", "m1", 8L, "AUTHORIZATION", "{}", 42L);

        assertThat(event.data().get("updatedAt")).isEqualTo(42L);
    }

    @Test
    void content原样带着不重新解析() {
        String content = "{\"status\":\"EXPIRED\",\"fields\":[]}";

        assertThat(JSONUtil.parseObj(RealtimeEvent.messageUpdated("c1", "m1", 1L, "AUTHORIZATION",
            content, 1L).json()).getJSONObject("data").getStr("content")).isEqualTo(content);
    }
}
