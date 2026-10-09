package com.virtheart.palink.core.model;

import com.virtheart.palink.core.agent.PersonaTools;
import com.virtheart.palink.core.agent.SandboxCallContext;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.mapper.AgentMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 自我设定那一段的四条口径（spec §2 + 本轮复核）：只带非空、全空整段不出现、契约那句必须带着工具名在、
 * 以及 {@code expect_*} 比的那一份值必须原样出现在这一段里。
 *
 * <p>为什么钉"年纪没设定就不出现那一行"：写一行「年纪：未知」进提示词，模型就会真去回答
 * "我不知道自己多大"，而正确的行为是根本不提这件事。
 *
 * <p>第四条不是排版偏好：模型只能抄它看得见的东西，而 {@code expect_*} 比的是列里的原始串。
 * 最后那条用例把这条不变式跑成真调用。
 */
class PersonaPromptTest {

    private static Agent agent(String gender, Integer age, String likes, String persona) {
        Agent agent = new Agent();
        agent.setGender(gender);
        agent.setAge(age);
        agent.setLikes(likes);
        agent.setPersona(persona);
        return agent;
    }

    @Test
    void 四个字段全空时整段不出现() {
        assertThat(PersonaPrompt.compose(agent(null, null, null, null))).isEmpty();
        // UNKNOWN 是"没填"的默认值，它不该变成一行给模型看
        assertThat(PersonaPrompt.compose(agent("UNKNOWN", null, "", null))).isEmpty();
    }

    @Test
    void 只带非空字段_年纪没设定就不出现那一行() {
        String text = PersonaPrompt.compose(agent("FEMALE", null, "", "话少，但交代的事会做完"));

        assertThat(text).contains("性别：女").contains("话少，但交代的事会做完");
        assertThat(text).doesNotContain("年纪");
    }

    @Test
    void 喜好按逗号切成多行并丢掉空项() {
        String text = PersonaPrompt.compose(agent("MALE", 28, "手冲咖啡, ,深夜写代码,", null));

        assertThat(text).contains("性别：男").contains("年纪：28");
        assertThat(text).contains("- 手冲咖啡").contains("- 深夜写代码");
        // 空项不许留成一行光秃秃的 "- "
        assertThat(text).doesNotContain("- \n").doesNotContain("- $");
    }

    /**
     * 三条"改坏了也照样绿"的口径，全都长在人手写进库的那种行上，所以各钉一条断言：
     *
     * <p>① 0 是真岁数（{@code Agent#getAge} 的注释与 V3 的列注释都写明"NULL=未设定，0 有意义"），
     * 把它跟 null 混为一谈就少给模型一行——而 {@code getAge() != null && getAge() > 0} 那种写法
     * 恰好会静默吃掉 0 岁。
     * ② 列是 VARCHAR 不是枚举，DBA 手改出来的行不保证大小写；只认大写就等于这条设定整体丢失。
     * ③ {@code persona} 只剩空白、{@code likes} 只有逗号时空白时等于没设定：出「人格：」这种
     * 值为空的行，就是递给模型一个"你得凭空回答"的字段——spec §2 明确不许。
     */
    @Test
    void 人手写进库的行_0岁要出现_小写枚举要认_纯空白不出现() {
        assertThat(PersonaPrompt.compose(agent("UNKNOWN", 0, " , ", null)))
            .contains("年纪：0").doesNotContain("喜好").doesNotContain("人格");
        assertThat(PersonaPrompt.compose(agent("female", null, null, null))).contains("性别：女");
        assertThat(PersonaPrompt.compose(agent("UNKNOWN", null, " , ", "   \n "))).isEmpty();
    }

    @Test
    void 契约那句带着工具名一起进提示词() {
        String text = PersonaPrompt.compose(agent("FEMALE", null, null, null));

        assertThat(text).contains("agent_update_persona").contains("不在你的记忆里");
    }

    @Test
    void 外壳与原有系统提示词的关系_有设定才加壳_没有就原样() {
        assertThat(PersonaPrompt.systemPromptOf(agent("UNKNOWN", null, "", null)))
            .isEqualTo("你是 PA联界 的智能体。");
        assertThat(PersonaPrompt.systemPromptOf(agent("FEMALE", null, "", null)))
            .startsWith("你是 PA联界 的智能体。\n\n<自我设定>\n性别：女");
    }

    @Test
    void 自定义系统提示词排在自我设定之前() {
        Agent agent = agent("FEMALE", null, "", null);
        agent.setSystemPrompt("你是设计师小联。");

        assertThat(PersonaPrompt.systemPromptOf(agent))
            .startsWith("你是设计师小联。\n\n<自我设定>");
    }

    /**
     * 性别行带库里那一串（本轮复核的 Important 2）：{@code expect_gender} 比的是列里的原始值，
     * 只给译名的话，模型无论多诚实都抄不到它没见过的 "FEMALE"，第一次提议必然被 {@code expect_mismatch} 拒。
     */
    @Test
    void 性别行带原值_模型才抄得到expect_gender要的那一份() {
        assertThat(PersonaPrompt.compose(agent("FEMALE", null, null, null)))
            .contains("性别：女（原值 FEMALE）");
        // 小写是 DBA 手改出来的现实：括号里带的是列里那一串，不是被译名替换掉的写法
        assertThat(PersonaPrompt.compose(agent("female", null, null, null)))
            .contains("性别：女（原值 female）");
    }

    /**
     * 喜好表头带拆行之前的整串：下面的 bullet 是加工过的（按逗号拆开、逐项 trim），
     * 而 {@code expect_likes} 要的是拆之前那一整串——只留 bullet 就等于要一个模型没见过的值。
     */
    @Test
    void 喜好表头带原值_模型才抄得到expect_likes要的那一整串() {
        String text = PersonaPrompt.compose(agent(null, null, "手冲咖啡, 黑胶", null));

        assertThat(text).contains("喜好（原值：手冲咖啡, 黑胶）：")
            .contains("- 手冲咖啡").contains("- 黑胶");
    }

    /**
     * 跨类不变式，也是本次修复的回归门：把 {@code compose} 渲染出来的原值<b>原样</b>填进
     * {@code expect_*}，提议就必须过。红了就意味着"提示词"和"复核门"说的是两种话——
     * 模型照抄提示词却每次都被拒，是这个工具最坏的一种坏法。
     */
    @Test
    void 照抄提示词里的原值就能过expect_复核() {
        Agent stored = new Agent();
        stored.setId(1L);
        stored.setUserId(7L);
        stored.setGender("FEMALE");
        stored.setAge(25);
        // 带一个逗号后的空格：这正是拆成 bullet 之后与列里那一串长得不一样的一种写法
        stored.setLikes("手冲咖啡, 黑胶");
        stored.setPersona("话少，但交代的事会做完");
        String prompt = PersonaPrompt.compose(stored);

        // 四个 expect_* 一律从渲染结果里取，测试不替模型"知道"库里到底存的是什么
        String expectGender = bracketed(prompt, "性别：女（原值 ");
        Integer expectAge = Integer.valueOf(lineAfter(prompt, "年纪："));
        String expectLikes = bracketed(prompt, "喜好（原值：");
        String expectPersona = lineAfter(prompt, "人格：");

        AgentMapper mapper = mock(AgentMapper.class);
        when(mapper.update(any(Agent.class), any())).thenReturn(1);
        String json = new PersonaTools(mapper, stored, new SandboxCallContext(1L, 7L, 3L, "c1"))
            .updatePersona(null, 26, "深夜写代码", null, expectGender, expectAge, expectLikes, expectPersona);

        assertThat(json).contains("\"ok\":true").contains("\"age\":26");
    }

    /** 取 {@code open} 之后到下一个全角右括号那一段——模型能照抄的就是这一段。 */
    private static String bracketed(String prompt, String open) {
        int from = prompt.indexOf(open);
        assertThat(from).as("提示词里应当出现这一段：" + open).isNotNegative();
        int start = from + open.length();
        int end = prompt.indexOf('）', start);
        assertThat(end).as(open + " 后面该有个闭合的右括号").isNotNegative();
        return prompt.substring(start, end);
    }

    /** 取"一行一个值"那种行的行内容（年纪、人格）。 */
    private static String lineAfter(String prompt, String prefix) {
        return prompt.lines().filter(line -> line.startsWith(prefix)).findFirst()
            .map(line -> line.substring(prefix.length()).trim())
            .orElseThrow(() -> new AssertionError("提示词里没有以" + prefix + "开头的行"));
    }
}
