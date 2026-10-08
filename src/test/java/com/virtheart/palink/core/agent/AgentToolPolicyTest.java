package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.Agent;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工具白名单走 cue_agent.tools_allow / tools_deny（这两列到今天还空着，正好接上）。
 *
 * <p>三条口径要在测试里定死，否则会各自发挥：
 * 白名单为空 = 不限制（不是"一个都不许"，那会让今天所有已建 Agent 突然失去沙盒）；
 * 黑名单优先级高于白名单（spec §5）；比对时大小写与空格都不敏感（人是手写这几列的）。
 */
class AgentToolPolicyTest {

    private static Agent agent(String allow, String deny) {
        Agent agent = new Agent();
        agent.setToolsAllow(allow);
        agent.setToolsDeny(deny);
        return agent;
    }

    @Test
    void 白名单为空时不限制() {
        assertThat(AgentToolPolicy.allowed(agent(null, null), "sandbox_exec")).isTrue();
        assertThat(AgentToolPolicy.allowed(agent("", ""), "sandbox_exec")).isTrue();
        assertThat(AgentToolPolicy.allowed(agent("   ", null), "sandbox_exec")).isTrue();
    }

    @Test
    void 白名单列了才放行() {
        Agent only = agent("sandbox_read_file", null);

        assertThat(AgentToolPolicy.allowed(only, "sandbox_read_file")).isTrue();
        assertThat(AgentToolPolicy.allowed(only, "sandbox_exec")).isFalse();
    }

    @Test
    void 黑名单压过白名单() {
        Agent agent = agent(null, "sandbox_write_file");

        assertThat(AgentToolPolicy.allowed(agent, "sandbox_write_file")).isFalse();
        assertThat(AgentToolPolicy.allowed(agent, "sandbox_exec")).isTrue();
    }

    @Test
    void 比对忽略大小写与空格() {
        Agent agent = agent(" SANDBOX_EXEC , sandbox_write_file ", null);

        assertThat(AgentToolPolicy.allowed(agent, "sandbox_exec")).isTrue();
        assertThat(AgentToolPolicy.allowed(agent, "sandbox_write_file")).isTrue();
    }
}
