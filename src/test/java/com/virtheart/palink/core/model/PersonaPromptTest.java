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
