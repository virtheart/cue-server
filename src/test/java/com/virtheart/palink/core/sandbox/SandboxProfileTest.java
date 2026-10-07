package com.virtheart.palink.core.sandbox;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DEV 档的三个数字是 spec §3.1 的口径，放在这里是为了让它有一处能对得上。
 * 改这三个数必须同时改 spec，别只改代码。
 */
class SandboxProfileTest {

    @Test
    void dev档位是一核一G最长三十分钟() {
        assertThat(SandboxProfile.DEV.cpuMillis()).isEqualTo(1000);
        assertThat(SandboxProfile.DEV.memoryMb()).isEqualTo(1024);
        assertThat(SandboxProfile.DEV.maxLifetimeSeconds()).isEqualTo(1800L);
    }

    @Test
    void 只有dev一档() {
        assertThat(SandboxProfile.values()).hasSize(1);
    }
}
