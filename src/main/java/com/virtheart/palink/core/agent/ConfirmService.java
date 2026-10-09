package com.virtheart.palink.core.agent;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.virtheart.palink.core.model.MessageWriter;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import io.agentscope.core.message.ToolUseBlock;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 授权请求的账本与卡片。
 *
 * <p>卡片内容只从 {@link ToolUseBlock#getInput()} 生成（spec §4.2）：用户点头的那份参数与
 * 恢复时真正执行的那份，必须是同一份数据的两个视图。
 *
 * <p>这条同源性也解释了为什么卡片里没有任何"当前设定"的整段复述：系统提示词那份
 * {@code <自我设定>} 是本轮开始前拼的（{@code AgentReplyService} 每任务只拼一次），而一次任务里
 * 连着提两次改动时工具视图已经前进。旧值因此只从这一行的档案取，且只取被提议的那几项。
 */
@Service
@RequiredArgsConstructor
public class ConfirmService {

    /**
     * 提议键 → 卡片上的中文标签。只认识 persona 那四个键，别的工具将来自己扩。
     *
     * <p>这里的迭代顺序<b>就是</b>卡片上的行序（性别、年纪、喜好、人格描述），所以用 LinkedHashMap 而不是
     * {@code Map.of}：被挂起那次的 input 在框架里会被防御拷贝成 HashMap，遍历顺序由键的哈希决定，
     * 跟着它走等于让同一份提议在端上换一副行序。
     */
    private static final Map<String, String> LABELS = labelTable();

    private final PendingConfirmMapper pendingMapper;

    private final MessageWriter messageWriter;

    /**
     * 卡片消息的 content。
     *
     * @param agent  当前档案（旧值从这来）
     * @param block  被挂起的那次调用
     * @param status 见 {@link ConfirmStates}
     * @return JSON：{@code {toolCallId,toolName,title,status,fields:[{key,label,oldValue,newValue}]}}
     */
    public static String cardContent(Agent agent, ToolUseBlock block, String status) {
        Map<String, Object> input = block.getInput();
        JSONArray fields = new JSONArray();
        for (Map.Entry<String, String> label : LABELS.entrySet()) {
            // 认不出的键进不了循环（循环由 LABELS 驱动），值为 null 的也不算提议：
            // PersonaTools 把 null 当作"这一项不改"，列出来就是让用户去点头一件什么都不会发生的事
            Object proposed = input.get(label.getKey());
            if (proposed == null) {
                continue;
            }
            fields.add(new JSONObject()
                .set("key", label.getKey())
                .set("label", label.getValue())
                .set("oldValue", oldValueOf(agent, label.getKey()))
                .set("newValue", displayValue(label.getKey(), proposed)));
        }
        return new JSONObject()
            .set("toolCallId", block.getId())
            .set("toolName", block.getName())
            // 标题看"这次调用里有没有被提议的 persona 键"，而不是第一个键：真实的提议总是带着
            // expect_* 那几个复核值，它们在这份 HashMap 里可能排在最前面，跟着首个键走
            // 同一份内容就会在"想更新自己的设定"和"想执行一个操作"之间来回跳。
            .set("title", fields.isEmpty()
                ? "「" + agent.getName() + "」想执行一个操作" : "「" + agent.getName() + "」想更新自己的设定")
            .set("status", status)
            .set("fields", fields)
            .toString();
    }

    /**
     * 把一次挂起落成账本 + 会话里的一张卡片。
     *
     * <p>顺序是"先插账本、再发消息、最后回填 messageId"：反过来一旦账本插入失败，会话里就留下
     * 一张点了没反应的卡片——那比少一张卡更糟。
     *
     * @param task  当前任务（提供 conversationId / agentId / userId）
     * @param agent 当前档案
     * @param block 被挂起的调用
     * @return 落库后的行
     */
    public PendingConfirm openCard(AgentTask task, Agent agent, ToolUseBlock block) {
        PendingConfirm row = new PendingConfirm();
        row.setConversationId(task.getConversationId());
        row.setAgentId(task.getAgentId());
        row.setUserId(task.getUserId());
        row.setToolCallId(block.getId());
        row.setToolName(block.getName());
        row.setProposed(JSONUtil.toJsonStr(new JSONObject()
            .set("id", block.getId()).set("name", block.getName()).set("input", block.getInput())));
        row.setStatus(ConfirmStates.PENDING);
        row.setExpiresAt(LocalDateTime.now().plusMinutes(ConfirmPolicy.TTL_MINUTES));
        pendingMapper.insert(row);

        Document doc = messageWriter.append(task.getConversationId(), "AGENT",
            task.getAgentId(), "AUTHORIZATION", cardContent(agent, block, ConfirmStates.PENDING), "FINAL");
        row.setMessageId(doc.getObjectId("_id").toHexString());
        pendingMapper.updateById(row);
        return row;
    }

    /**
     * @return 按卡片行序排好的标签表（不可变；行序的解释见 {@link #LABELS} 字段注释）
     */
    private static Map<String, String> labelTable() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("gender", "性别");
        labels.put("age", "年纪");
        labels.put("likes", "喜好");
        labels.put("persona", "人格描述");
        return Collections.unmodifiableMap(labels);
    }

    /**
     * @param key   persona 四键之一
     * @param agent 当前档案
     * @return 卡片上那一行的旧值；库里存的是枚举值或数字，这里出的是给人看的那份
     */
    private static String oldValueOf(Agent agent, String key) {
        return switch (key) {
            case "gender" -> displayGender(agent.getGender());
            case "age" -> agent.getAge() == null ? "" : String.valueOf(agent.getAge());
            case "likes" -> agent.getLikes() == null ? "" : agent.getLikes();
            case "persona" -> agent.getPersona() == null ? "" : agent.getPersona();
            default -> "";
        };
    }

    /**
     * @param key   提议的键
     * @param value 提议的新值（{@link #cardContent} 已保证非 null）
     * @return 卡片上那一行的新值
     */
    private static String displayValue(String key, Object value) {
        if ("gender".equals(key)) {
            return displayGender(String.valueOf(value));
        }
        return String.valueOf(value);
    }

    /** 卡片给人看，所以是"女"而不是 FEMALE；库里存的仍是枚举值。 */
    private static String displayGender(String gender) {
        if ("MALE".equalsIgnoreCase(gender)) {
            return "男";
        }
        if ("FEMALE".equalsIgnoreCase(gender)) {
            return "女";
        }
        return "未设定";
    }
}
