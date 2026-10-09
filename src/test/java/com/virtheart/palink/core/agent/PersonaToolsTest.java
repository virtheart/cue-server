package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.mapper.AgentMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 提议改自我设定时，"复核"发生在执行那一刻，不是模型说什么时候就什么时候。
 *
 * <p>为什么必须有这一层：卡片挂起的几分钟里库里那份值可能已经变了（用户在别处改过、
 * 或另一个会话里 Agent 自己改过一次）。不比对就写，等于让一次几分钟前的记忆覆盖现在的库。
 * 框架只管"要不要问人"，这个比对是我们的责任。
 *
 * <p>本类不测写库（那是 Task 11 门控测试在真库上做的事），但**分两个构造口子**：
 * 被拒的那几条走 {@link #tools()}，第一个构造参数是 null——比对/校验没通过时 mapper 一次都不该被碰，
 * 传 null 就是让它被碰时立刻以 NullPointerException 暴露，而不是安静地假装通过；
 * 走到 {@code ok:true} 的两条走 {@link #accepted()}，写那一列必须存在（真实 mapper 返回影响行数 1），
 * 否则 {@code rows == 0} 会被判成 {@code agent_gone}。
 */
class PersonaToolsTest {

    private static final SandboxCallContext CONTEXT = new SandboxCallContext(1L, 7L, 3L, "c1");

    private static Agent stored() {
        Agent agent = new Agent();
        agent.setId(1L);
        agent.setUserId(7L);
        agent.setGender("FEMALE");
        agent.setAge(25);
        agent.setLikes("手冲咖啡");
        agent.setPersona("话少，但交代的事会做完");
        return agent;
    }

    private static PersonaTools tools() {
        return new PersonaTools(null, stored(), CONTEXT);
    }

    /** 比对通过之后要真写那一行：mapper 只被 stub 成"影响 1 行"，不验它写了什么（Task 11 的账）。 */
    private static PersonaTools accepted() {
        AgentMapper mapper = mock(AgentMapper.class);
        when(mapper.update(any(Agent.class), any())).thenReturn(1);
        return new PersonaTools(mapper, stored(), CONTEXT);
    }

    @Test
    void expect_与库里一致时才认这次提议() {
        assertThat(accepted().updatePersona("FEMALE", 26, null, null,
            "FEMALE", 25, "手冲咖啡", "话少，但交代的事会做完")).contains("\"ok\":true");
    }

    @Test
    void expect_对不上时不写并回当前值让模型重读() {
        String json = tools().updatePersona("FEMALE", 26, null, null,
            "FEMALE", 24, "手冲咖啡", "话少，但交代的事会做完");

        assertThat(json).contains("\"ok\":false").contains("expect_mismatch").contains("\"age\":25");
    }

    @Test
    void 没提议的字段不要求对应的expect() {
        assertThat(accepted().updatePersona(null, 26, null, null, null, 25, null, null))
            .contains("\"ok\":true");
    }

    @Test
    void 非法取值在执行前就被拒而不是等库报错() {
        assertThat(tools().updatePersona("OTHER", null, null, null, "FEMALE", null, null, null))
            .contains("bad_gender");
        assertThat(tools().updatePersona(null, 999, null, null, null, null, null, null))
            .contains("bad_age");
        assertThat(tools().updatePersona(null, null, null, "x".repeat(2001), null, null, null, null))
            .contains("bad_persona");
        assertThat(tools().updatePersona(null, null, "y".repeat(256), null, null, null, null, null))
            .contains("bad_likes");
    }

    @Test
    void 一个字段都没提议时什么都不做() {
        assertThat(tools().updatePersona(null, null, null, null, null, null, null, null))
            .contains("nothing_to_change");
    }

    @Test
    void 工具名与权限表用的是同一个常量() {
        assertThat(ToolsMeta.nameOf(PersonaTools.class, "updatePersona"))
            .isEqualTo(AgentPermissions.PERSONA_TOOL);
    }
}
