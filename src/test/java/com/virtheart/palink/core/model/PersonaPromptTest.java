package com.virtheart.palink.core.model;

import com.virtheart.palink.entity.Agent;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自我设定那一段的三条口径（spec §2）：只带非空、全空整段不出现、契约那句必须带着工具名在。
 *
 * <p>为什么钉"年纪没设定就不出现那一行"：写一行「年纪：未知」进提示词，模型就会真去回答
 * "我不知道自己多大"，而正确的行为是根本不提这件事。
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
}
