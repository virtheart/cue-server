package com.virtheart.palink.core.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 信封与 pong 是客户端写死解析的对外契约：信封恰为 {@code v/type/data} 三键
 * （客户端对未知 type 忽略，但认不出信封就没得谈），pong 是那串字面量
 * （客户端 30 秒一个 ping，回复对不上按异常走重连）。
 *
 * <p>data 里业务字段的成型（message.created 七个字段、epoch 毫秒）是 Task 2 工厂的事，
 * 本类不抢；这里的 data 用两个随便的键，钉的是"原样嵌套"。
 */
class RealtimeEventTest {

    @Test
    void 信封恰好三键且data原样嵌套() throws Exception {
        RealtimeEvent event = new RealtimeEvent("message.created", Map.of("conversationId", "66f0", "seq", 42L));

        JsonNode root = new ObjectMapper().readTree(event.json());

        assertThat(root.properties().stream().map(Map.Entry::getKey).toList())
            .as("客户端按三键解析，多键少键都可能整包忽略")
            .containsExactlyInAnyOrder("v", "type", "data");
        assertThat(root.path("v").asInt()).isEqualTo(1);
        assertThat(root.path("type").asText()).isEqualTo("message.created");
        assertThat(root.path("data").path("conversationId").asText()).isEqualTo("66f0");
        assertThat(root.path("data").path("seq").asLong()).isEqualTo(42L);
    }

    @Test
    void pong是那串写死的字面量() {
        assertThat(RealtimeEvent.pongJson()).isEqualTo("{\"v\":1,\"type\":\"pong\"}");
    }
}
