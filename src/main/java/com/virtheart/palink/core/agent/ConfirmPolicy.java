package com.virtheart.palink.core.agent;

/** 授权卡的时限。入队前作废与回收器共用这一个数，写两遍就是在等它俩漂移。 */
public final class ConfirmPolicy {

    /** 30 分钟没人点就作废：够一顿饭，短到不会留下"上周的确认请求"。 */
    public static final int TTL_MINUTES = 30;

    private ConfirmPolicy() {
    }
}
