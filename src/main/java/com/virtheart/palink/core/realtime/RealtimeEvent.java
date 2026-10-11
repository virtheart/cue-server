package com.virtheart.palink.core.realtime;

import cn.hutool.json.JSONConfig;
import cn.hutool.json.JSONUtil;

import java.util.LinkedHashMap;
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

    /**
     * hutool 的 JSONConfig 默认 {@code ignoreNullValue=true}（null 值整个键消失），
     * 与旧 Jackson 口径（{@code "agentId":null} 显式写出）不同——data 里 agentId 可为 null，
     * 显式 null 与缺键对客户端虽都按缺省处理，但这层的纪律是"值不变"，所以显式关掉。
     */
    private static final JSONConfig CONFIG = JSONConfig.create().setIgnoreNullValue(false);

    /**
     * @return 序列化后的 JSON；自伤形状在这里抛，由发送口兜
     */
    public String json() {
        try {
            return JSONUtil.createObj(CONFIG)
                .set("v", 1)
                .set("type", type)
                .set("data", data)
                .toString();
        }
        catch (Exception ex) {
            throw new IllegalStateException("事件序列化失败 type=" + type, ex);
        }
    }

    /** @return pong 的 JSON（客户端 30 秒一个 ping，任何非 pong 回复都算异常） */
    public static String pongJson() {
        return "{\"v\":1,\"type\":\"pong\"}";
    }

    /**
     * 新消息事件。{@code digest} 由调用方传入——MessageWriter 写会话行时算好的那一份，
     * 别在这里重算（同一份口径只活在一个地方）。
     *
     * @param conversationId 会话 id（hex 字符串）
     * @param seq            该消息在会话内的序号
     * @param agentId        归属 Agent
     * @param senderType     USER / AGENT / SYSTEM
     * @param type           消息类型（TEXT/IMAGE/FILE/ORDER/AUTHORIZATION）
     * @param digest         列表摘要（与 ConversationVO.lastDigest 同一份）
     * @param lastMessageAt  事件发生时刻，epoch 毫秒
     * @return 事件
     */
    public static RealtimeEvent messageCreated(String conversationId, long seq, Long agentId,
                                               String senderType, String type, String digest,
                                               long lastMessageAt) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("conversationId", conversationId);
        data.put("seq", seq);
        data.put("agentId", agentId);
        data.put("senderType", senderType);
        data.put("type", type);
        data.put("digest", digest);
        data.put("lastMessageAt", lastMessageAt);
        return new RealtimeEvent("message.created", data);
    }

    /**
     * 一条已存在的消息内容变了（②的授权卡：PENDING → ALLOWED / DENIED / EXPIRED）。
     *
     * <p>带整份新 {@code content}，端上按 {@code messageId} 整体替换，不做字段合并。
     *
     * @param conversationId 会话 id
     * @param messageId      被改那条消息的 id
     * @param seq            那条消息的 seq（端上判断要不要重取整页用）
     * @param type           消息类型，与创建时同一个值
     * @param content        改完之后的 content
     * @param updatedAt      epoch 毫秒
     * @return 事件
     */
    public static RealtimeEvent messageUpdated(String conversationId, String messageId, long seq,
                                               String type, String content, long updatedAt) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("conversationId", conversationId);
        data.put("messageId", messageId);
        data.put("seq", seq);
        data.put("type", type);
        data.put("content", content);
        data.put("updatedAt", updatedAt);
        return new RealtimeEvent("message.updated", data);
    }
}
