package com.virtheart.palink.core.sandbox;

import java.util.Set;

/**
 * 沙盒状态机（spec §3.3）。
 *
 * <p>RESERVED 是专门加的一态，不是多余的中间步：先占位把额度计入余量，再去锁外慢慢建 Pod。
 * 建失败转 FAILED，额度自然消失——不会出现"Pod 建了一半而账上没记"的空窗。
 */
public final class SandboxStates {

    public static final String RESERVED = "RESERVED";

    public static final String STARTING = "STARTING";

    public static final String RUNNING = "RUNNING";

    public static final String RELEASING = "RELEASING";

    public static final String RELEASED = "RELEASED";

    public static final String FAILED = "FAILED";

    public static final String LOST = "LOST";

    /** 非终态集合：与 cue_sandbox.active_flag 生成列里的判定必须一模一样，两处不同步等于没有约束。 */
    private static final Set<String> ACTIVE = Set.of(RESERVED, STARTING, RUNNING, RELEASING);

    private static final Set<String> TERMINAL = Set.of(RELEASED, FAILED, LOST);

    private SandboxStates() {
    }

    /**
     * @param state 待判状态
     * @return 是否占着 1:1 额度
     */
    public static boolean isActive(String state) {
        return ACTIVE.contains(state);
    }

    /**
     * @param state 待判状态
     * @return 是否终态
     */
    public static boolean isTerminal(String state) {
        return TERMINAL.contains(state);
    }

    /** @return 非终态状态集合 */
    public static Set<String> activeStates() {
        return ACTIVE;
    }
}
