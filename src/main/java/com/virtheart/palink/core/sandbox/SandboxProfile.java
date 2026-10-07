package com.virtheart.palink.core.sandbox;

/**
 * 沙盒档位。一期只有 DEV 一档：代码执行 + 装包，无桌面、无浏览器、不可接管（spec §3.1）。
 *
 * <p>做成枚举而不是表：档位是发布物的一部分，镜像与资源规格必须一起改才自洽，
 * 让它躺在库里反而会出现"改了行忘了改镜像"的两张皮。
 */
public enum SandboxProfile {

    /** Python 3.12 + Node 22 + 常用编译链，允许出网 pip/npm。 */
    DEV(1000, 1024, 1800L);

    /** 申请的 CPU，毫核；与 cue_sandbox.cpu_millis 同单位。 */
    private final int cpuMillis;

    /** 申请的内存，MB；与 cue_sandbox.memory_mb 同单位。 */
    private final int memoryMb;

    /** 最长存活秒数，同时落进 Pod 的 activeDeadlineSeconds——服务端挂了也由 K8s 收掉。 */
    private final long maxLifetimeSeconds;

    /**
     * 三个数字随枚举常量写死，档位才是发布物的一部分。
     *
     * @param cpuMillis 申请的 CPU，毫核
     * @param memoryMb 申请的内存，MB
     * @param maxLifetimeSeconds 最长存活秒数
     */
    SandboxProfile(int cpuMillis, int memoryMb, long maxLifetimeSeconds) {
        this.cpuMillis = cpuMillis;
        this.memoryMb = memoryMb;
        this.maxLifetimeSeconds = maxLifetimeSeconds;
    }

    /**
     * 取该档位申请的 CPU。
     *
     * @return 毫核（milli-cores），与 cue_sandbox.cpu_millis 同单位
     */
    public int cpuMillis() {
        return cpuMillis;
    }

    /**
     * 取该档位申请的内存。
     *
     * @return MB，与 cue_sandbox.memory_mb 同单位
     */
    public int memoryMb() {
        return memoryMb;
    }

    /**
     * 取该档位的最长存活时间，沙盒存活时长的唯一来源。
     *
     * @return 秒数，同时落进 Pod 的 activeDeadlineSeconds
     */
    public long maxLifetimeSeconds() {
        return maxLifetimeSeconds;
    }
}
