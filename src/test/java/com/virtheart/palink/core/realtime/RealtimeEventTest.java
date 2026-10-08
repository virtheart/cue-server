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
 * <p>{@code message.created} 的 data 形状（七个字段一个不少、lastMessageAt 是 epoch 毫秒、
 * null 显式写出）由 {@link RealtimeEvent#messageCreated} 工厂负责，本类一并钉住。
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

    @Test
    void messageCreated工厂七个data字段一个不少() throws Exception {
        RealtimeEvent event = RealtimeEvent.messageCreated(
            "66f0c0ffee", 42L, 7L, "AGENT", "TEXT", "这条消息的摘要", 1759999999999L);

        JsonNode root = new ObjectMapper().readTree(event.json());

        assertThat(root.path("v").asInt()).isEqualTo(1);
        assertThat(root.path("type").asText()).isEqualTo("message.created");
        JsonNode data = root.path("data");
        assertThat(data.properties().stream().map(Map.Entry::getKey).toList())
            .as("spec §3.2 的七个字段：少一个客户端就地更新就缺一块")
            .containsExactlyInAnyOrder(
                "conversationId", "seq", "agentId", "senderType", "type", "digest", "lastMessageAt");
        assertThat(data.path("conversationId").asText()).isEqualTo("66f0c0ffee");
        assertThat(data.path("seq").asLong()).isEqualTo(42L);
        assertThat(data.path("agentId").asLong()).isEqualTo(7L);
        assertThat(data.path("senderType").asText()).isEqualTo("AGENT");
        assertThat(data.path("type").asText()).isEqualTo("TEXT");
        assertThat(data.path("digest").asText()).isEqualTo("这条消息的摘要");
        assertThat(data.path("lastMessageAt").isNumber())
            .as("epoch 毫秒必须是数字：客户端直接当毫秒时间戳用，字符串会被解析拒掉")
            .isTrue();
        assertThat(data.path("lastMessageAt").asLong()).isEqualTo(1759999999999L);
    }

    @Test
    void messageCreated的agentId为null时显式写出null() throws Exception {
        RealtimeEvent event = RealtimeEvent.messageCreated("66f0", 1L, null, "SYSTEM", "TEXT", "d", 1L);

        JsonNode data = new ObjectMapper().readTree(event.json()).path("data");

        assertThat(data.has("agentId"))
            .as("hutool 默认 ignoreNullValue=true 会把整个键吞掉；本层延续旧 Jackson 口径：显式 null（JSONConfig 已关掉忽略）")
            .isTrue();
        assertThat(data.path("agentId").isNull()).isTrue();
    }
}
