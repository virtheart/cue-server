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
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 卡片内容是从被挂起那次调用的 input 里长出来的，不是模型又描述了一遍。
 *
 * <p>为什么钉这个形状：用户在卡上要点头的就是"年纪 25→26"这几行字，它们必须与恢复时框架
 * 真正执行的那份参数同源。从模型的话里二次生成一份，就是让用户去确认一份和实际执行不同的东西。
 *
 * <p>同一层的另外两条：
 * <ol>
 *   <li><b>行序固定</b>：{@code ToolUseBlock} 的 input 在框架里会被防御拷贝成一份 HashMap，
 *       遍历顺序由键的哈希决定。卡片行序跟着它走，同样内容的两次提议就会在端上换个样子。</li>
 *   <li><b>账本先于卡片</b>：先发消息再插账本时，一旦插入失败，会话里就留下一张点了没反应的卡片，
 *       而那比少一张卡更糟。这条只能由 {@link ConfirmService#openCard} 的用例钉。</li>
 * </ol>
 */
class ConfirmCardTest {

    /** 卡片消息落进的那个会话（openCard 只把它转给 MessageWriter，不解析它）。 */
    private static final String CONVERSATION = "6712a3b4c5d6e7f8a9b0c1d2";

    private static Agent agent() {
        Agent agent = new Agent();
        agent.setId(1L);
        agent.setUserId(7L);
        agent.setName("小联");
        agent.setGender("FEMALE");
        agent.setAge(25);
        agent.setLikes("手冲咖啡");
        agent.setPersona("话少");
        return agent;
    }

    private static AgentTask task() {
        AgentTask task = new AgentTask();
        task.setId(7L);
        task.setAgentId(1L);
        task.setUserId(7L);
        task.setConversationId(CONVERSATION);
        return task;
    }

    private static JSONObject card(ToolUseBlock block) {
        return JSONUtil.parseObj(ConfirmService.cardContent(agent(), block, ConfirmStates.PENDING));
    }

    /** 卡片上那几行的标签，按显示顺序。 */
    private static List<String> labelsOf(JSONObject card) {
        JSONArray fields = card.getJSONArray("fields");
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            labels.add(fields.getJSONObject(i).getStr("label"));
        }
        return labels;
    }

    @Test
    void 卡片只列真被提议改的字段并带上旧值() {
        JSONObject json = card(new ToolUseBlock("call-1", AgentPermissions.PERSONA_TOOL,
            Map.of("age", 26, "persona", "话少但会追问")));

        assertThat(json.getStr("toolCallId")).isEqualTo("call-1");
        assertThat(json.getStr("status")).isEqualTo("PENDING");
        assertThat(json.getJSONArray("fields")).hasSize(2);
        assertThat(json.getJSONArray("fields").getJSONObject(0).getStr("label")).isEqualTo("年纪");
        assertThat(json.getJSONArray("fields").getJSONObject(0).getStr("oldValue")).isEqualTo("25");
        assertThat(json.getJSONArray("fields").getJSONObject(0).getStr("newValue")).isEqualTo("26");
        // 没提议的性别不许出现
        assertThat(json.toString()).doesNotContain("性别");
        // 卡片的顶层形状钉死：那五键就是全部，别处再塞一个键（最典型的是提示词文本或模型的原话）
        // 就等于让用户点头的东西和恢复时执行的东西不再是同一份数据
        assertThat(json.keySet()).containsExactlyInAnyOrder("toolCallId", "toolName", "title", "status", "fields");
    }

    @Test
    void 性别显示成人看的字而不是枚举值() {
        JSONObject json = card(new ToolUseBlock("call-2", AgentPermissions.PERSONA_TOOL,
            Map.of("gender", "MALE")));

        assertThat(json.getJSONArray("fields").getJSONObject(0).getStr("oldValue")).isEqualTo("女");
        assertThat(json.getJSONArray("fields").getJSONObject(0).getStr("newValue")).isEqualTo("男");
    }

    @Test
    void 未知工具挂起时给得出兜底卡而不是白屏() {
        JSONObject json = card(new ToolUseBlock("call-3", "some_future_tool", Map.of("a", 1)));

        assertThat(json.getStr("toolName")).isEqualTo("some_future_tool");
        assertThat(json.getJSONArray("fields")).isEmpty();
        // 兜底不等于假装是 persona：标题里不许出现"设定"
        assertThat(json.getStr("title")).doesNotContain("设定");
    }

    /**
     * 行序由卡片自己定，不由那份 input 的遍历顺序定：内容相同、键的写入顺序相反的两份提议，
     * 在端上必须是同一张卡。
     *
     * <p>两条都写全四项而不是各写两项：{@code ToolUseBlock} 会把传进来的 map 防御拷贝成 HashMap，
     * 于是"来源顺序"在块内根本不存在，只有键集合决定遍历顺序（实测这四项的哈希序是
     * persona、gender、age、likes——与这里的期望序不同，所以跟着遍历顺序走的写法会红）。
     */
    @Test
    void 四项全提议时行序固定为性别年纪喜好人格描述() {
        Map<String, Object> forward = new LinkedHashMap<>();
        forward.put("gender", "MALE");
        forward.put("age", 26);
        forward.put("likes", "夜跑");
        forward.put("persona", "话少但会追问");
        Map<String, Object> backward = new LinkedHashMap<>();
        backward.put("persona", "话少但会追问");
        backward.put("likes", "夜跑");
        backward.put("age", 26);
        backward.put("gender", "MALE");

        assertThat(labelsOf(card(new ToolUseBlock("call-4", AgentPermissions.PERSONA_TOOL, forward))))
            .containsExactly("性别", "年纪", "喜好", "人格描述");
        assertThat(labelsOf(card(new ToolUseBlock("call-5", AgentPermissions.PERSONA_TOOL, backward))))
            .containsExactly("性别", "年纪", "喜好", "人格描述");
    }

    /** 不认识的那个键不许挤进卡片：用户点头的只能是真会被写进档案的那几行。 */
    @Test
    void 混入不认识的键时只出被提议的那一项() {
        JSONObject json = card(new ToolUseBlock("call-6", AgentPermissions.PERSONA_TOOL,
            Map.of("age", 26, "some_future_key", "别写进卡片")));

        assertThat(labelsOf(json)).containsExactly("年纪");
        assertThat(json.toString()).doesNotContain("some_future_key");
    }

    /**
     * 标题按<b>工具名</b>判（等不等于 {@code AgentPermissions.PERSONA_TOOL}），
     * 既不按第一个键判，也不按"fields 有没有内容"判。
     *
     * <p>不按第一个键：真实的提议总是带着 {@code expect_*} 那几个复核值（{@code PersonaTools} 要求它们），
     * 而 {@code expect_persona} 在 input 的哈希序里正好排在 {@code persona} 前面——跟着遍历顺序走，
     * 同一份内容就会在"想更新自己的设定"和"想执行一个操作"之间来回跳。
     * 不按 fields：四个提议值全是 null 时 fields 是空的，而 {@code toolName} 明明写着 persona 工具，
     * 那时说"想执行一个操作"就是卡片在说谎（见下面那条退化形状的用例）。
     */
    @Test
    void 带着expect_复核值的提议标题仍说改设定() {
        JSONObject json = card(new ToolUseBlock("call-7", AgentPermissions.PERSONA_TOOL,
            Map.of("persona", "话少但会追问", "expect_persona", "话少")));

        assertThat(json.getStr("title")).isEqualTo("「小联」想更新自己的设定");
        assertThat(labelsOf(json)).containsExactly("人格描述");
    }

    /**
     * {@code PersonaTools} 把 null 当"这一项不改"，卡片跟着同一个口径：
     * 列出"年纪：25 →（空）"就是让用户去点头一件什么都不会发生的事。
     */
    @Test
    void 值为null的键不算被提议() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("age", null);
        input.put("persona", "话少但会追问");
        JSONObject json = card(new ToolUseBlock("call-8", AgentPermissions.PERSONA_TOOL, input));

        assertThat(labelsOf(json)).containsExactly("人格描述");
    }

    /**
     * 退化形状：调的确实是 {@code agent_update_persona}，但四个提议值全是 null（一个都不改）。
     *
     * <p>标题按<b>工具名</b>判，所以这张卡仍然说"更新自己的设定"——判据换成"fields 非空"时它就掉到
     * "想执行一个操作"，而 {@code toolName} 明明写着 persona 工具，那是卡片在说谎。
     * fields 保持为空是对的（没有一行会真被写进档案），但卡片照发：用户必须能拒绝，
     * 批准后工具回 {@code nothing_to_change} 是可接受的结果。
     */
    @Test
    void 四个提议值全为null时标题仍说设定而fields仍为空() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("gender", null);
        input.put("age", null);
        input.put("likes", null);
        input.put("persona", null);
        JSONObject json = card(new ToolUseBlock("call-11", AgentPermissions.PERSONA_TOOL, input));

        assertThat(json.getStr("title")).isEqualTo("「小联」想更新自己的设定");
        assertThat(json.getJSONArray("fields")).isEmpty();
    }

    @Test
    void openCard先落账本再发卡片并回填messageId() {
        PendingConfirmMapper mapper = mock(PendingConfirmMapper.class);
        MessageWriter writer = mock(MessageWriter.class);
        ObjectId cardId = new ObjectId();
        when(writer.append(any(), any(), any(), any(), any(), any())).thenReturn(new Document("_id", cardId));
        // 记下 insert 被调用**当时**的 message_id：openCard 回填的是同一个实例，事后从 captor 里读
        // 只会读到已经填好的那个 ObjectId（第一版就是这么写的，红在"expected "" but was 那个 hex"上），
        // 那等于什么都没钉
        AtomicReference<String> messageIdAtInsert = new AtomicReference<>();
        doAnswer(invocation -> {
            messageIdAtInsert.set(((PendingConfirm) invocation.getArgument(0)).getMessageId());
            return 1;
        }).when(mapper).insert(any(PendingConfirm.class));
        LocalDateTime before = LocalDateTime.now();

        PendingConfirm row = new ConfirmService(mapper, writer, mock(TaskQueue.class))
            .openCard(task(), agent(), new ToolUseBlock("call-9", AgentPermissions.PERSONA_TOOL,
                Map.of("age", 26)));
        LocalDateTime after = LocalDateTime.now();

        // 顺序本身：先问"这张卡开过没有" → 插入 → 发消息 → 回填。把 insert 挪到 append 之后，
        // 或把那一问撤掉（那就等于放任同一次调用再插一次撞 uk_tool_call），这一条就红。
        // 那一问的<b>两个参数各捕获一次</b>：只比方法名的话，"递给它的归属是谁"这一半没人钉，
        // 而 tool_call_id 是模型侧发的号——少了归属，这一问会答出别人账上那一行。
        InOrder ordered = inOrder(mapper, writer);
        ArgumentCaptor<String> askedCallId = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Long> askedUserId = ArgumentCaptor.forClass(Long.class);
        ordered.verify(mapper).selectByToolCallId(askedCallId.capture(), askedUserId.capture());
        assertThat(askedCallId.getValue()).isEqualTo("call-9");
        assertThat(askedUserId.getValue()).as("复用查找带着本轮任务的归属人").isEqualTo(7L);
        ordered.verify(mapper).insert(any(PendingConfirm.class));
        // 交给 insert 的那一瞬 message_id 必须是空串而不是 null：V3 那一列 NOT NULL 且没有默认值，
        // 而 MyBatis-Plus 把 null 字段整个从 INSERT 里省掉（yaml 的 db-config 没有 insert-strategy
        // 覆盖）——留 null 在真库上就是 ERROR 1364、每一次 ASKING 都任务失败。
        // 这一条只钉形状，"空串真插得进去"由门控的 PersonaSchemaConstraintTest 在真库上钉。
        assertThat(messageIdAtInsert.get())
            .as("账本行以空串占位交给 insert（null 会被 MyBatis-Plus 整列省掉）").isEqualTo("");
        ordered.verify(writer).append(eq(CONVERSATION), eq("AGENT"), eq(1L), eq("AUTHORIZATION"),
            anyString(), eq("FINAL"));
        ordered.verify(mapper).updateById(any(PendingConfirm.class));

        assertThat(row.getConversationId()).isEqualTo(CONVERSATION);
        assertThat(row.getAgentId()).isEqualTo(1L);
        assertThat(row.getUserId()).isEqualTo(7L);
        assertThat(row.getToolCallId()).isEqualTo("call-9");
        assertThat(row.getToolName()).isEqualTo(AgentPermissions.PERSONA_TOOL);
        assertThat(row.getStatus()).isEqualTo("PENDING");
        // 30 分钟用字面量而不是 ConfirmPolicy 的引用：那个常量被改小时这条要能响（TTL 是 Task 10 回收器的口径）
        assertThat(row.getExpiresAt()).isBetween(before.plusMinutes(30), after.plusMinutes(30));
        assertThat(row.getMessageId()).isEqualTo(cardId.toHexString());

        // 恢复时框架按 ToolUseBlock.id 配对，所以 proposed 存的是整块而不是"参数"（Task 9 读的就是这三键）
        JSONObject proposed = JSONUtil.parseObj(row.getProposed());
        assertThat(proposed.getStr("id")).isEqualTo("call-9");
        assertThat(proposed.getStr("name")).isEqualTo(AgentPermissions.PERSONA_TOOL);
        assertThat(proposed.getJSONObject("input").getInt("age")).isEqualTo(26);
    }

    /**
     * 同一次调用已经有账本行时<b>复用那一行</b>：不插、不发卡片消息、不改回填（I-3 的兜住）。
     *
     * <p>为什么这条必须存在：一条回合同时挂两块、用户只点了其中一块时，框架会把没被应答的那块
     * 重新停在 ASKING 上再交回 {@code AgentReplyService#handleAsking}，于是同一个
     * {@code tool_call_id} 会被第二次交给 {@code openCard}。那一列上是裸唯一键
     * {@code uk_tool_call}（V3:30），照原样再插一次就是 {@code DuplicateKey} ⇒ 任务 FAILED ⇒
     * 用户这次点下去什么也没留下。
     *
     * <p>这一条同时钉住<b>问出去的就是这次调用的 id 加本轮的归属人</b>：桩按 {@code ("call-12", 7L)}
     * 具名作答，传错参数（传工具名、传会话 id、传 null、传档案的归属人）就一律问不到那行，
     * 于是又走回插行的路而红。撞号那一半另有一条用例（{@code 同一个调用id落在别人账上时…}）。
     * 至于"这两个参数落进 SQL 之后走的是不是 {@code tool_call_id} 与 {@code user_id} 那两列"，
     * 本层钉不住（MyBatis-Plus 延迟绑定，Task 5 / 8 / 9 同一面墙），归 Task 11 的真库断言。
     */
    @Test
    void 同一次调用已经有行时复用那一行而不重开卡片() {
        PendingConfirmMapper mapper = mock(PendingConfirmMapper.class);
        MessageWriter writer = mock(MessageWriter.class);
        // 卡片消息照旧"落得成"：不兜住时那条 insert 的断言要红在"多插了一行"上，而不是先炸在 null 上
        when(writer.append(any(), any(), any(), any(), any(), any()))
            .thenReturn(new Document("_id", new ObjectId()));
        PendingConfirm existing = new PendingConfirm();
        existing.setId(42L);
        existing.setToolCallId("call-12");
        existing.setStatus(ConfirmStates.PENDING);
        existing.setMessageId("");
        when(mapper.selectByToolCallId("call-12", 7L)).thenReturn(existing);

        PendingConfirm row = new ConfirmService(mapper, writer, mock(TaskQueue.class))
            .openCard(task(), agent(), new ToolUseBlock("call-12", AgentPermissions.PERSONA_TOOL,
                Map.of("age", 26)));

        // 交给用户的就是账本里那一行本身（不是新造的一份，也不许顺手改它的状态）
        assertThat(row).isSameAs(existing);
        verify(mapper, never()).insert(any(PendingConfirm.class));
        verify(mapper, never()).updateById(any(PendingConfirm.class));
        verify(writer, never()).append(any(), any(), any(), any(), any(), any());
    }

    /**
     * 同一个 {@code tool_call_id} 已经落在<b>别人</b>账上时，那一行不许成为本轮的卡片：按本轮归属去问
     * 问不出来，就照"没有行"处理——新开一行，新行的 {@code user_id} 是本轮任务的。
     *
     * <p>为什么这条必须存在（上一轮给 {@code openCard} 加复用查找时带进来的那条 Important）：
     * {@code tool_call_id} 是模型供应商发的号，
     * 不是本系统生成的，同一个模型在两个用户的会话里给出同一个 id 完全可能。复用那一问若不带归属，
     * 用户 B 那一轮挂起的块会命中用户 A 的行：B 既没有新账本行也没有卡片（回合停在"仍等表态"），
     * 而他后来点的那张卡在 {@code ConfirmService#decide} 里 404，能查到的那条装的还是 A 的参数。
     *
     * <p>桩是<b>按两个参数分别作答</b>的，所以它是判别子：递给归属的是档案的 {@code userId}（这里 99）
     * 就会拿到别人那一行并走复用的路，递本轮任务的 {@code userId}（7）才问不出东西。
     * "这两个参数进 SQL 之后走的确实是 {@code tool_call_id} 与 {@code user_id} 那两列"本层仍然钉不住
     * （mock 压根不渲染 SQL，MyBatis-Plus 延迟绑定那一面墙的第四次），归 Task 11 的真库断言。
     *
     * <p>新开那一行在真库上会撞 {@code uk_tool_call}（V3:30 是<b>全局</b>裸唯一键）⇒ 任务响亮地 FAILED。
     * 这是有意的换法：静默借用别人的行换成一次看得见失败，跨租户撞号要开得出卡得先改那条键的语义，
     * 而归因在控制器的账上（见 {@code PendingConfirmMapper#selectByToolCallId} 的 javadoc）。
     */
    @Test
    void 同一个调用id落在别人账上时按本轮归属新开一行() {
        PendingConfirmMapper mapper = mock(PendingConfirmMapper.class);
        MessageWriter writer = mock(MessageWriter.class);
        when(writer.append(any(), any(), any(), any(), any(), any()))
            .thenReturn(new Document("_id", new ObjectId()));
        PendingConfirm foreign = new PendingConfirm();
        foreign.setId(77L);
        foreign.setUserId(99L);
        foreign.setToolCallId("call-13");
        foreign.setStatus(ConfirmStates.PENDING);
        foreign.setMessageId("507f1f77bcf86cd799439011");
        when(mapper.selectByToolCallId("call-13", 99L)).thenReturn(foreign);
        when(mapper.selectByToolCallId("call-13", 7L)).thenReturn(null);

        // 档案的归属人刻意与任务的归属人不同：写成同一个值，这条就退化成"传没传第二个参数"
        Agent foreignOwned = agent();
        foreignOwned.setUserId(99L);
        PendingConfirm row = new ConfirmService(mapper, writer, mock(TaskQueue.class))
            .openCard(task(), foreignOwned, new ToolUseBlock("call-13", AgentPermissions.PERSONA_TOOL,
                Map.of("age", 26)));

        ArgumentCaptor<String> askedCallId = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Long> askedUserId = ArgumentCaptor.forClass(Long.class);
        verify(mapper).selectByToolCallId(askedCallId.capture(), askedUserId.capture());
        assertThat(askedCallId.getValue()).isEqualTo("call-13");
        assertThat(askedUserId.getValue()).as("递给复用查找的归属是本轮任务的人").isEqualTo(7L);

        ArgumentCaptor<PendingConfirm> inserted = ArgumentCaptor.forClass(PendingConfirm.class);
        verify(mapper).insert(inserted.capture());
        assertThat(inserted.getValue()).isSameAs(row);
        assertThat(row.getUserId()).isEqualTo(7L);
        assertThat(row.getToolCallId()).isEqualTo("call-13");
        // 新开就是真的新开：卡片照发，别人那一行一次都不许被读出来当成本轮的卡。
        // 回填 messageId 那一步归 先落账本再发卡片并回填messageId 那条钉，这里只认它没替别人那一行动过手
        verify(writer).append(eq(CONVERSATION), eq("AGENT"), eq(1L), eq("AUTHORIZATION"), anyString(),
            eq("FINAL"));
        ArgumentCaptor<PendingConfirm> backfilled = ArgumentCaptor.forClass(PendingConfirm.class);
        verify(mapper).updateById(backfilled.capture());
        assertThat(backfilled.getValue()).isSameAs(row);
        assertThat(row.getToolCallId()).isEqualTo("call-13");
    }

    /**
     * 已经有行时<b>复用不看它的状态</b>：终态行（这里是回收器写的 EXPIRED）同样原样返回——
     * 既不新开一行，也不再发一张卡。
     *
     * <p>这条钉的是<b>当前的选择</b>，不是说它是最优解。矛盾态（回收器已把这条标成 EXPIRED，而上下文里
     * 还挂着这个块）下的收场因此是确定的：卡片不重开、也不新开，用户点不动（{@code decide} 认它是终态），
     * 这一轮停在"仍等表态"。改这个选择要先定"答一张卡是否该把整批挂起调用一起答掉"那条批量语义，
     * 那条决定归控制器（{@code ConfirmService#openCard} 的 javadoc 记着同一件事）。
     */
    @Test
    void 已有行是终态时同样复用既不重开也不新开() {
        PendingConfirmMapper mapper = mock(PendingConfirmMapper.class);
        MessageWriter writer = mock(MessageWriter.class);
        when(writer.append(any(), any(), any(), any(), any(), any()))
            .thenReturn(new Document("_id", new ObjectId()));
        PendingConfirm expired = new PendingConfirm();
        expired.setId(43L);
        expired.setUserId(7L);
        expired.setToolCallId("call-14");
        expired.setStatus(ConfirmStates.EXPIRED);
        expired.setMessageId("507f1f77bcf86cd799439012");
        when(mapper.selectByToolCallId("call-14", 7L)).thenReturn(expired);

        PendingConfirm row = new ConfirmService(mapper, writer, mock(TaskQueue.class))
            .openCard(task(), agent(), new ToolUseBlock("call-14", AgentPermissions.PERSONA_TOOL,
                Map.of("age", 26)));

        assertThat(row).isSameAs(expired);
        verify(mapper, never()).insert(any(PendingConfirm.class));
        verify(mapper, never()).updateById(any(PendingConfirm.class));
        verify(writer, never()).append(any(), any(), any(), any(), any(), any());
    }

    /** 账本写不进去就不许发消息：反过来留下的是一张点了没反应的卡片。 */
    @Test
    void 账本插入失败时会话里不许留下卡片消息() {
        PendingConfirmMapper mapper = mock(PendingConfirmMapper.class);
        MessageWriter writer = mock(MessageWriter.class);
        when(mapper.insert(any(PendingConfirm.class))).thenThrow(new IllegalStateException("写不进去"));

        assertThatThrownBy(() -> new ConfirmService(mapper, writer, mock(TaskQueue.class)).openCard(task(), agent(),
            new ToolUseBlock("call-10", AgentPermissions.PERSONA_TOOL, Map.of("age", 26))))
            .isInstanceOf(IllegalStateException.class);

        verify(writer, never()).append(any(), any(), any(), any(), any(), any());
        verify(mapper, never()).updateById(any(PendingConfirm.class));
    }
}
