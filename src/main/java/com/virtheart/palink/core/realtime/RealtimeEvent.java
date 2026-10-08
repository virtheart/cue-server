package com.virtheart.palink.core.realtime;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * 服务端→客户端事件信封：{@code {"v":1,"type":…,"data":{…}}}。
 *
 * <p>三条纪律：
 * ① {@code type} 是唯一的扩展点，客户端对未知 type 一律忽略（spec §3.2）——
 *    子项目②要加"授权请求/消息更新"就直接加新 type，不改信封形状；
 * ② 时间字段一律 epoch 毫秒，不落任何人类读的格式化时间（那是 REST VO 的事）；
 * ③ 序列化失败只可能发生在"我们把 Map 塞成了非法形状"这种自伤场景——
 *    这一层选择抛，由发送口（T2 的 Hub）兜住并记日志。
 */
public record RealtimeEvent(String type, Map<String, Object> data) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * @return 序列化后的 JSON；自伤形状在这里抛，由发送口兜
     */
    public String json() {
        try {
            return MAPPER.writeValueAsString(Map.of("v", 1, "type", type, "data", data));
        }
        catch (Exception ex) {
            throw new IllegalStateException("事件序列化失败 type=" + type, ex);
        }
    }

    /** @return pong 的 JSON（客户端 30 秒一个 ping，任何非 pong 回复都算异常） */
    public static String pongJson() {
        return "{\"v\":1,\"type\":\"pong\"}";
    }
}
