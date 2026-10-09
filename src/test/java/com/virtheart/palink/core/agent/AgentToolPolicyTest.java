package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.Agent;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工具白名单走 cue_agent.tools_allow / tools_deny（这两列到今天还空着，正好接上）。
 *
 * <p>四条口径要在测试里定死，否则会各自发挥：
 * 白名单为空 = 不限制（不是"一个都不许"，那会让今天所有已建 Agent 突然失去沙盒）；
 * 黑名单优先级高于白名单（spec §5）；比对时大小写与空格都不敏感（人是手写这几列的）；
 * 黑名单那一半个独可问（{@code denied}）——自我设定工具不归白名单管、却归黑名单管，
 * 工厂注册它之后只能按这半个判断摘它。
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

    /**
     * 黑名单那半个判断要能单独问：自我设定工具不吃白名单（spec §0 决定 5，它是 Agent 的自带能力），
     * 所以工厂注册它之后只能按 {@code denied} 摘——拿 {@code allowed} 去问会连带把白名单也算进去，
     * 等于给一个"不支配它"的名单开了支配它的口子。
     */
    @Test
    void denied只看黑名单不看白名单() {
        assertThat(AgentToolPolicy.denied(agent(null, AgentPermissions.PERSONA_TOOL), AgentPermissions.PERSONA_TOOL))
            .isTrue();
        // 口径与 allowed 同：这几列是人手写进库的，大小写与空格都不敏感
        assertThat(AgentToolPolicy.denied(agent(null, " AGENT_UPDATE_PERSONA "), AgentPermissions.PERSONA_TOOL))
            .isTrue();
        assertThat(AgentToolPolicy.denied(agent(null, "sandbox_exec"), AgentPermissions.PERSONA_TOOL)).isFalse();
        // 白名单里写了它，denied 也照样说"没被拉黑"： deny 与 allow 各查各的
        assertThat(AgentToolPolicy.denied(agent(AgentPermissions.PERSONA_TOOL, null), AgentPermissions.PERSONA_TOOL))
            .isFalse();
        // 空白名单/空黑名单的写法与 allowed 一致（null、空串、纯空格都算"没有"）
        assertThat(AgentToolPolicy.denied(agent(null, "   "), AgentPermissions.PERSONA_TOOL)).isFalse();
    }
}
