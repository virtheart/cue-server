package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.virtheart.palink.entity.Agent;

import java.util.ArrayList;
import java.util.List;

/**
 * 自我设定 → 系统提示词那一段（spec §2）。
 *
 * <p>四条口径，一条一个测试钉着：①只带非空字段，"年纪：未知"那种行是给模型添乱；
 * ②四个都空就返回空串、整段不出现，外壳也不出现；③段尾固定一句契约说明，把"这些值在档案里、
 * 不在记忆里"和"要改只能调 {@code agent_update_persona}"钉在离字段最近的地方；
 * ④{@code agent_update_persona} 的 {@code expect_*} 比哪一份，这一段就得把那一份原样摆出来——
 * 所以性别行在译名之外带"（原值 FEMALE）"，喜好表头在 bullet 之外带拆行之前的整串。
 * 少了第四条，模型照提示词抄 {@code expect_*} 会必然对不上（译名与拆行都是这里加工出来的，
 * 加工过的值抄不出原始值）。
 *
 * <p>为什么单独一个类而不是塞进 {@code AgentReplyService}：这段文本是**契约**（模型会照着它决定
 * 怎么改自己），而组装点每轮都要过它；放在 runner 里就只能靠起 Spring 才能验，而它不需要任何东西。
 */
public final class PersonaPrompt {

    /**
     * 工具名以字面量写在这里，而它的权威是 {@code AgentPermissions.PERSONA_TOOL}：
     * {@code PersonaTools} 的 {@code @Tool(name = ...)} 引用的就是那个常量，不是另一处字面量。
     * 两头的漂移各有一条断言钉着——{@code AgentPermissionsTest} 比这句契约与那个常量，
     * {@code PersonaToolsTest} 比 {@code @Tool} 上实际登记的名字与同一个常量。
     *
     * <p>包级私有：外部包要核对这句契约，走公开的 {@code compose}——那才是模型真读到的文本；
     * 为了别的包读常量而放开可见性，等于让一个生产代码的形态由测试的位置决定。
     */
    static final String CONTRACT = "以上字段存在你的档案里，不在你的记忆里；要改它们只能调用 "
        + "agent_update_persona 提议、由用户确认。改哪一项，就把那一行显示的原值一字不改填进它对应的 "
        + "expect_*，对不上这次提议会被拒。不要凭印象回答这几项，也不要说“我记住了”。";

    private PersonaPrompt() {
    }

    /**
     * 组装点该调的那个：基础提示词 + 自我设定那段（有的话）。
     *
     * @param agent 智能体行
     * @return 交给 {@code ReActAgent.Builder.sysPrompt} 的完整文本
     */
    public static String systemPromptOf(Agent agent) {
        String base = StrUtil.blankToDefault(agent.getSystemPrompt(), "你是 PA联界 的智能体。");
        String persona = compose(agent);
        return persona.isEmpty() ? base : base + "\n\n<自我设定>\n" + persona + "\n</自我设定>";
    }

    /**
     * 只出自我设定那一段，不含基础提示词与外壳。
     *
     * @param agent 智能体行，可为 null
     * @return 那段文本；四个字段都没有时是空串
     */
    public static String compose(Agent agent) {
        if (agent == null) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        String gender = genderOf(agent.getGender());
        if (gender != null) {
            // 括号里带的是列里那一串：agent_update_persona 的 expect_gender 比的就是它，
            // 只给译名就等于要一个模型抄不到的值（译名是这里现加工的）。
            lines.add("性别：" + gender + "（原值 " + agent.getGender().trim() + "）");
        }
        if (agent.getAge() != null) {
            lines.add("年纪：" + agent.getAge());
        }
        List<String> likes = likesOf(agent.getLikes());
        if (!likes.isEmpty()) {
            // 表头带拆行之前的整串：expect_likes 要的是这一份，bullet 是加工过的、拆完就不复原了
            lines.add("喜好（原值：" + agent.getLikes().trim() + "）：");
            for (String item : likes) {
                lines.add("- " + item);
            }
        }
        if (StrUtil.isNotBlank(agent.getPersona())) {
            lines.add("人格：" + agent.getPersona().trim());
        }
        if (lines.isEmpty()) {
            return "";
        }
        lines.add(CONTRACT);
        return String.join("\n", lines);
    }

    /**
     * 库里存的是枚举值，给模型看的是中文。
     *
     * @param gender 列值，可为 null
     * @return 男 / 女；UNKNOWN 与空都返回 null，意思是"这一行不要出现"
     */
    private static String genderOf(String gender) {
        if ("MALE".equalsIgnoreCase(gender)) {
            return "男";
        }
        if ("FEMALE".equalsIgnoreCase(gender)) {
            return "女";
        }
        return null;
    }

    /**
     * 逗号分隔 → 逐项 trim、丢空。人手写进库的东西两侧总有空格（同 {@code AgentToolPolicy} 的口径）。
     *
     * @param likes 列值，可为 null；全是空白也算"没有"
     * @return 切好的条目，保持列里的顺序；一项都没有时是空列表，不是 null
     */
    private static List<String> likesOf(String likes) {
        List<String> items = new ArrayList<>();
        if (StrUtil.isBlank(likes)) {
            return items;
        }
        for (String item : likes.split(",")) {
            if (!item.trim().isEmpty()) {
                items.add(item.trim());
            }
        }
        return items;
    }
}
