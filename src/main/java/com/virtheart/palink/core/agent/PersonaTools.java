package com.virtheart.palink.core.agent;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.util.Objects;

/**
 * 改自己设定那四个字段的工具。
 *
 * <p>它是本仓第一个"进程内 facade 直接写业务表"的 {@code @Tool}（之前四个都只碰沙盒）。
 * 归属仍走构造注入的 {@link SandboxCallContext}：模型传不进 agentId，也就改不了别人的档案。
 *
 * <p><b>没有配套的"读"工具</b>：当前值每轮都在系统提示词里（{@code PersonaPrompt}），
 * 再给一个读工具就是第二份口径 + 多一次往返。
 *
 * <p><b>执行时机</b>：这个工具在权限表里是 ASK，所以方法体只在用户点"同意"之后才跑；
 * {@code expect_*} 的比对因此正好落在"提议之后、写入之前"这一刻。
 *
 * <p><b>比对只覆盖这次真的在改的那一项</b>：没提议的字段一个字节都不写，要求它先报个
 * {@code expect_*} 等于让模型为自己不碰的东西作证（用例
 * {@code 没提议的字段不要求对应的expect} 钉这条）。
 */
public class PersonaTools {

    /** persona 列是 TEXT，但界面上这是一段话不是文章。 */
    static final int PERSONA_MAX = 2000;

    /** likes 列宽 255：超了自己拒，比让 MySQL 按 sql_mode 决定是截断还是报错清楚。 */
    static final int LIKES_MAX = 255;

    /** 年纪上界。这是档案语义上的上界，不是 SMALLINT UNSIGNED 的物理上界。 */
    static final int AGE_MAX = 200;

    private final AgentMapper agentMapper;

    /** 本轮读到的那行：比对与卡片旧值都取自它，不再二次查询。 */
    private final Agent snapshot;

    private final SandboxCallContext context;

    public PersonaTools(AgentMapper agentMapper, Agent snapshot, SandboxCallContext context) {
        this.agentMapper = agentMapper;
        this.snapshot = snapshot;
        this.context = context;
    }

    /**
     * @param gender        要改成的性别，null=不改
     * @param age           要改成的年纪，null=不改
     * @param likes         要改成的喜好（逗号分隔），null=不改
     * @param persona       要改成的人格描述，null=不改
     * @param expectGender  模型看到的当前性别
     * @param expectAge     模型看到的当前年纪
     * @param expectLikes   模型看到的当前喜好
     * @param expectPersona 模型看到的当前人格描述
     * @return JSON：{@code {ok:true,changed:{...}}} 或 {@code {ok:false,reason,current:{...}}}
     */
    @Tool(name = AgentPermissions.PERSONA_TOOL, readOnly = false, concurrencySafe = false,
        description = "提议修改你自己的性别、年纪、喜好、人格描述。这四个值存在你的档案里，不在你的记忆里；"
            + "当前值就在你的系统提示词里。改动需要用户在界面上确认。"
            + "把每个要改的项所对应的当前值原样填进 expect_*，对不上这次提议会被拒。")
    public String updatePersona(
        @ToolParam(name = "gender", required = false,
            description = "MALE / FEMALE / UNKNOWN") String gender,
        @ToolParam(name = "age", required = false, description = "年纪，整数") Integer age,
        @ToolParam(name = "likes", required = false,
            description = "喜好，逗号分隔，例如：手冲咖啡,深夜写代码") String likes,
        @ToolParam(name = "persona", required = false, description = "人格描述，一段话") String persona,
        @ToolParam(name = "expect_gender", required = false,
            description = "你当前看到的 gender 原值") String expectGender,
        @ToolParam(name = "expect_age", required = false,
            description = "你当前看到的 age 原值") Integer expectAge,
        @ToolParam(name = "expect_likes", required = false,
            description = "你当前看到的 likes 原值") String expectLikes,
        @ToolParam(name = "expect_persona", required = false,
            description = "你当前看到的 persona 原值") String expectPersona) {

        String bad = validate(gender, age, persona, likes);
        if (bad != null) {
            return new JSONObject().set("ok", false).set("reason", bad)
                .set("current", currentJson()).toString();
        }
        if (gender == null && age == null && likes == null && persona == null) {
            return new JSONObject().set("ok", false).set("reason", "nothing_to_change").toString();
        }
        // 比对一律按"trim 后相等"，空串与 null 视为同一种"没值"：库里 likes 是空串而模型省略了
        // expect_likes，不该被判成对不上。每一项都只在"这次要改它"时才要求对应的 expect_*。
        if ((gender != null && !same(expectGender, snapshot.getGender()))
            || (age != null && !Objects.equals(expectAge, snapshot.getAge()))
            || (likes != null && !same(expectLikes, snapshot.getLikes()))
            || (persona != null && !same(expectPersona, snapshot.getPersona()))) {
            // current 必须回：模型拿到真值才知道是该重读再提一次，还是承认自己看错了
            return new JSONObject().set("ok", false).set("reason", "expect_mismatch")
                .set("current", currentJson()).toString();
        }

        Agent patch = new Agent();
        patch.setId(context.agentId());
        patch.setUserId(context.userId());
        if (gender != null) {
            patch.setGender(gender.trim().toUpperCase());
        }
        if (age != null) {
            patch.setAge(age);
        }
        if (likes != null) {
            patch.setLikes(likes.trim());
        }
        if (persona != null) {
            patch.setPersona(persona.trim());
        }
        // 两个条件一起进 WHERE：只按 id 改，就是允许拿着别人的 id 改别人的档案
        int rows = agentMapper.update(patch, Wrappers.<Agent>lambdaUpdate()
            .eq(Agent::getId, context.agentId())
            .eq(Agent::getUserId, context.userId()));
        if (rows == 0) {
            return new JSONObject().set("ok", false).set("reason", "agent_gone").toString();
        }
        return new JSONObject().set("ok", true).set("changed", currentJson()).toString();
    }

    /**
     * @return 第一个不合法的取值理由；全部合法返回 null
     */
    private static String validate(String gender, Integer age, String persona, String likes) {
        if (gender != null && !gender.trim().matches("(?i)MALE|FEMALE|UNKNOWN")) {
            return "bad_gender";
        }
        if (age != null && (age < 0 || age > AGE_MAX)) {
            return "bad_age";
        }
        if (persona != null && persona.length() > PERSONA_MAX) {
            return "bad_persona";
        }
        if (likes != null && likes.length() > LIKES_MAX) {
            return "bad_likes";
        }
        return null;
    }

    private static boolean same(String expected, String actual) {
        return StrUtil.equals(StrUtil.trimToNull(expected), StrUtil.trimToNull(actual));
    }

    private JSONObject currentJson() {
        return new JSONObject()
            .set("gender", snapshot.getGender())
            .set("age", snapshot.getAge())
            .set("likes", snapshot.getLikes())
            .set("persona", snapshot.getPersona());
    }
}
