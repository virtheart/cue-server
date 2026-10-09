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
 * 走到 {@code ok:true} 的几条走 {@link #accepted()}，写那一列必须存在（真实 mapper 返回影响行数 1），
 * 否则 {@code rows == 0} 会被判成 {@code agent_gone}。
 * 只有 {@code 同一轮内第二次提议比对的是第一次写后的值} 那条就地 mock：它还得握着传进去的那一行本身，
 * 好同时钉住"工具不许原地改调用方给的那份 Agent"。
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
            "FEMALE", 25, "手冲咖啡", "话少，但交代的事会做完"))
            .contains("\"ok\":true")
            // 成功回包给的是写进去之后的值：模型刚把年纪改成 26，回它"年纪还是 25"
            // 会把同一轮的下一次提议直接带偏（它照着回包填 expect_*）。
            .contains("\"age\":26");
    }

    @Test
    void 同一轮内第二次提议比对的是第一次写后的值() {
        Agent stored = stored();
        AgentMapper mapper = mock(AgentMapper.class);
        when(mapper.update(any(Agent.class), any())).thenReturn(1);
        PersonaTools tools = new PersonaTools(mapper, stored, CONTEXT);
        tools.updatePersona(null, 26, null, null, null, 25, null, null);

        // 卡片挂起几分钟是常态，同一轮连着提两次也是常态。工具若一直读构造时那份快照，
        // 这第二次的 expectAge=26 会被判对不上——而库里此刻明明已经是 26。
        String second = tools.updatePersona(null, 27, null, null, null, 26, null, null);

        assertThat(second).contains("\"ok\":true").contains("\"age\":27");
        // 写后换的是工具内部那份视图，传进来的对象一个字节都不许动：
        // 它是 SandboxToolFactory.forTask 交给沙盒工具用的同一行，改它会外溢。
        assertThat(stored.getAge()).isEqualTo(25);
    }

    @Test
    void expect_对不上时不写并回当前值让模型重读() {
        String json = tools().updatePersona("FEMALE", 26, null, null,
            "FEMALE", 24, "手冲咖啡", "话少，但交代的事会做完");

        assertThat(json).contains("\"ok\":false").contains("expect_mismatch").contains("\"age\":25");
    }

    /**
     * 四项复核各钉一条（本轮复核的 Important 3）：上面那条只动年纪，另外三项把整条子句删掉
     * 全套照样绿——三扇门是虚的。这里每条只让**那一项**对不上，其它三项给对的值，
     * 这样红的只可能是这一项的门，而不是碰巧被邻居连坐。
     */
    @Test
    void 性别原值对不上时不写并回库里的性别() {
        String json = tools().updatePersona("MALE", null, null, null, "UNKNOWN", null, null, null);

        assertThat(json).contains("\"ok\":false").contains("expect_mismatch")
            .contains("\"gender\":\"FEMALE\"");
    }

    @Test
    void 喜好原值对不上时不写并回库里的喜好() {
        String json = tools().updatePersona(null, null, "夜跑", null, null, null, "手冲咖啡,黑胶", null);

        assertThat(json).contains("\"ok\":false").contains("expect_mismatch")
            .contains("\"likes\":\"手冲咖啡\"");
    }

    @Test
    void 人格原值对不上时不写并回库里的人格() {
        String json = tools().updatePersona(null, null, null, "话多", null, null, null, "话少");

        assertThat(json).contains("\"ok\":false").contains("expect_mismatch")
            .contains("\"persona\":\"话少，但交代的事会做完\"");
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

    /**
     * 长度要在 trim **之后**量：写入侧落的本来就是 trim 值，按 trim 前量的话
     * "正好写满 2000 字符 + 一个尾随空格"这种合法提议会被判 {@code bad_persona}，
     * 而模型收到的理由是"太长了"——它照建议删了一个字，库里于是永远差一个字。
     */
    @Test
    void 长度按trim后的写入值量_尾随空格不顶掉最后一格() {
        assertThat(accepted().updatePersona(null, null, null, "x".repeat(PersonaTools.PERSONA_MAX) + " ",
            null, null, null, "话少，但交代的事会做完")).contains("\"ok\":true");
        assertThat(accepted().updatePersona(null, null, "y".repeat(PersonaTools.LIKES_MAX) + " ", null,
            null, null, "手冲咖啡", null)).contains("\"ok\":true");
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
