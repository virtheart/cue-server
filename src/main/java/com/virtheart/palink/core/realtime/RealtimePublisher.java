package com.virtheart.palink.core.realtime;

/**
 * 事件发布口。本期只有内存实现（{@link WebSocketEventHub}）；
 * 将来多实例部署换成 Redis pub/sub 时，只换实现，调用方（MessageWriter）一行不动。
 */
public interface RealtimePublisher {

    /**
     * 推给这个用户的所有在线连接。**不许外抛**：发布失败只记日志——
     * 调用点（消息落库路径）的正确性不归这一层管。
     *
     * @param userId 接收者
     * @param event  事件
     */
    void publish(long userId, RealtimeEvent event);

    /**
     * @param userId 用户 id
     * @return 该用户当前是否有活连接（子项目⑤的在线抑制用；本期只做查询面）
     */
    boolean isOnline(long userId);
}
