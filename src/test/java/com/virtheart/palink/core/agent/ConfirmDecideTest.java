package com.virtheart.palink.core.agent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.model.MessageWriter;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.entity.dto.ConfirmDecisionDTO;
import com.virtheart.palink.mapper.AgentTaskMapper;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 表态只许生效一次，而"生效"的可见结果就是入一个恢复任务。
 *
 * <p>为什么这层用 mock 而不是真库（真库那条在 Task 11）：要钉的是**时序**——
 * 状态改不动时不许推事件、更不许入队；改成了就得按"读卡片 → 认领 → 入队 → 改卡"这个次序走一遍。
 * 重复点一次就多跑一次模型，那是要付钱也改不出新结果的事。
 *
 * <p>同一层的另外几条契约：
 * <ol>
 *   <li><b>恢复任务的排队键是卡片消息的 seq，不是账本行的 id</b>：两个自增空间不可比，
 *       排错序就会被普通回合的状态槽清理抹掉 ASKING 态（Task 3 的裁定）。取这个键必须在<b>认领之前</b>
 *       就完成校验——认领之后才炸，留下的是"账本终态、恢复没入队、卡片没改"那种没人会去查的残留。</li>
 *   <li><b>卡片没落成的残留行等于没有这条</b>：那种行既没有可点的卡，也没有消息 seq 可用来排队，
 *       所以必须原样不动地拒绝，由 Task 10 的回收器按 TTL 作废（{@code ConfirmService#openCard}）。</li>
 *   <li><b>没带 confirmed 的请求体不能变成一次拒绝</b>：端上（Task 12）发的是这两个字段，
 *       少一个字段就是用户没表过态，替他的 Agent 记一笔 DENIED 是伪造表态。</li>
 *   <li><b>归属在 Java 里也判一次</b>：查询里那个 {@code user_id} 条件是真库那道边界（Task 11 钉），
 *       但它在这层不可观察（MyBatis-Plus 把列名与参数推迟到渲染 SQL 时才取）。{@code uk_tool_call} 唯一
 *       ⇒ 按 toolCallId 最多回一行 ⇒ 拿那一行的 {@code userId} 再比一次，逻辑被删掉时这条就红。</li>
 *   <li><b>重复点已经落定的行返回成功</b>：卡片文档那时可能已经不在了，那种情形不许变成 404——
 *       控制器那句"重复提交同样返回成功"靠的是认领之前那次状态检查。</li>
 * </ol>
 *
 * <p>这层<b>钉不住</b>的两件事，都记在 Task 11 的账上：①查询里那个 {@code WHERE user_id}（桩看不见条件）；
 * ②{@code decide} 上那个事务真的回滚（mock 没有第二次请求，看不见"账本回到 PENDING"）。
 * 这里只钉"改卡那一步抛出去时异常原样传出"——吞掉它，事务就永远不会回滚。
 */
class ConfirmDecideTest {

    /** 卡片消息的 id：一个合法 ObjectId，decide 靠它把那张卡读回来。 */
    private static final String CARD_ID = "507f1f77bcf86cd799439012";

    /**
     * 卡片当时的 content。旧值 25 与新值 26 都在里面：表态后除 status 外一个字都不许变——
     * 那份旧值快照就是用户点头时看到的东西。
     */
    private static final String CARD_CONTENT = new JSONObject()
        .set("toolCallId", "call-1")
        .set("toolName", AgentPermissions.PERSONA_TOOL)
        .set("title", "「小联」想更新自己的设定")
        .set("status", ConfirmStates.PENDING)
        .set("fields", new JSONArray().put(new JSONObject()
            .set("key", "age").set("label", "年纪")
            .set("oldValue", "25").set("newValue", "26")))
        .toString();

    /** 卡片消息自己的 seq：恢复任务的排队键取它，不取 {@code cue_pending_confirm.id}（见 Task 3 的裁定）。 */
    private static final long CARD_SEQ = 8L;

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    private PendingConfirmMapper pendingMapper;
    private AgentTaskMapper taskMapper;
    private MessageWriter messageWriter;
    private ConfirmService service;
    private PendingConfirm row;
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        pendingMapper = mock(PendingConfirmMapper.class);
        taskMapper = mock(AgentTaskMapper.class);
        messageWriter = mock(MessageWriter.class);
        service = new ConfirmService(pendingMapper, messageWriter, new TaskQueue(taskMapper));
        row = new PendingConfirm();
        row.setId(5L);
        row.setUserId(7L);
        row.setAgentId(1L);
        row.setConversationId("c1");
        row.setToolCallId("call-1");
        row.setStatus(ConfirmStates.PENDING);
        row.setMessageId(CARD_ID);
        when(pendingMapper.selectOne(any())).thenReturn(row);
        stubCardFind(new Document("seq", CARD_SEQ).append("type", "AUTHORIZATION").append("content", CARD_CONTENT));
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);
    }

    @AfterEach
    void tearDown() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(ConfirmService.class);
    }

    /**
     * decide 在认领之前要把那张卡片读回来（既验它在，也取它的 seq 当排队键），所以这一步是 mock 的。
     * 传 null 就是"卡片机读到了但文档已经不在会话里"。
     */
    @SuppressWarnings("unchecked")
    private void stubCardFind(Document found) {
        MongoCollection<Document> messages = mock(MongoCollection.class);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(messageWriter.messages()).thenReturn(messages);
        when(messages.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(found);
    }

    @Test
    void 状态改不动时不入队也不推卡片() {
        when(pendingMapper.toTerminal(eq(5L), eq(ConfirmStates.ALLOWED), any())).thenReturn(0);

        service.decide(7L, "call-1", true);

        verify(messageWriter, never()).updateAndPublish(anyString(), anyString(), anyString());
        verify(taskMapper, never()).insert(any(AgentTask.class));
        // 连点两次、回收器抢先都走这条路：日志里那一行是唯一留痕，默默 return 等于事后查不到谁动过
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("INFO");
            assertThat(event.getFormattedMessage()).contains("已是终态");
        });
    }

    @Test
    void 改成了才推卡片并入队恢复任务() {
        when(pendingMapper.toTerminal(eq(5L), eq(ConfirmStates.DENIED), any())).thenReturn(1);
        // 这里不 stub updateAndPublish 的返回值：decide 一个字都不读它（卡片是整份替换，回不回
        // after-image 都不改变这条路径）。留一个"返回 Document"的桩等于在暗示一处并不存在的消费。

        service.decide(7L, "call-1", false);

        // 整条时序都要钉住（补充裁定的第 2 条）：读卡片 → 认领 → 入队 → 改卡。
        // "入队先于改卡"这一步花的是真钱（模型再跑一轮），反过来一次 Mongo 抖动就会把
        // "用户已经点了同意"静默丢掉；"读卡片先于认领"是因为认领之后就没有不改动任何东西的退路。
        InOrder ordered = inOrder(pendingMapper, messageWriter, taskMapper);
        ordered.verify(pendingMapper).selectOne(any());
        ordered.verify(messageWriter).messages();
        ordered.verify(pendingMapper).toTerminal(eq(5L), eq(ConfirmStates.DENIED), any());
        ArgumentCaptor<AgentTask> captor = ArgumentCaptor.forClass(AgentTask.class);
        ordered.verify(taskMapper).insert(captor.capture());
        ordered.verify(messageWriter).updateAndPublish(eq("c1"), eq(CARD_ID), anyString());

        AgentTask task = captor.getValue();
        assertThat(task.getTriggerType()).isEqualTo(TaskTrigger.CONFIRM);
        assertThat(task.getPendingConfirmId()).isEqualTo(5L);
        assertThat(task.getConversationId()).isEqualTo("c1");
        assertThat(task.getUserId()).isEqualTo(7L);
        assertThat(task.getAgentId()).isEqualTo(1L);
        assertThat(task.getStatus()).isEqualTo(TaskStates.QUEUED);
        assertThat(task.getError()).isEmpty();
        // 排队键是卡片消息的 seq（8），不是账本行的 id（5）：两个自增空间没有可比性，
        // 拿 id 排序会让恢复排到本会话已有任务之后，而普通回合先清状态槽——ASKING 就被抹了。
        assertThat(task.getSeq()).isEqualTo(CARD_SEQ);

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageWriter).updateAndPublish(eq("c1"), eq(CARD_ID), content.capture());
        JSONObject card = JSONUtil.parseObj(content.getValue());
        assertThat(card.getStr("status")).isEqualTo(ConfirmStates.DENIED);
        // fields 原样留着：事后按新档案重算就是另一张卡，"我确认的是不是这张"再也答不出来
        assertThat(card.keySet()).containsExactlyInAnyOrder("toolCallId", "toolName", "title", "status", "fields");
        assertThat(card.getJSONArray("fields").getJSONObject(0).getStr("oldValue")).isEqualTo("25");
    }

    /**
     * 这一条钉的是"<b>没有</b>这条记录"那一支：查不出来就说没有、并且什么都不写。
     *
     * <p>它<b>不</b>证明归属——mapper 是桩，递给它的条件长什么样在这里验不到：MyBatis-Plus 把列名与参数都推迟到
     * 渲染 SQL 时取（Task 5 给 cue_agent 那条 WHERE 记过同一处限制，探针是 {@code getSqlSegment()} 抛
     * "can not find lambda cache"）。归属由 {@link #别人的记录按不存在处理且什么都不写} 在 Java 那一半钉住，
     * SQL 里那个 {@code WHERE user_id} 仍由 Task 11 在真库上钉。
     */
    @Test
    void 没有这条记录时按不存在处理且什么都不写() {
        when(pendingMapper.selectOne(any())).thenReturn(null);

        assertThatThrownBy(() -> service.decide(8L, "call-1", true))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不存在");
        verifyNothingWritten();
    }

    /**
     * 归属的 Java 那一半：查询里那个 {@code user_id} 条件在真库挡越权，而这层看得见的是<b>回出来的那一行</b>。
     *
     * <p>{@code uk_tool_call} 唯一（V3 的账本表），所以按 toolCallId 最多回一行 —— 比这一行的 userId 就等于
     * 判归属，删掉那次比较这条用例立刻红（前一条做不到，因为它只让 stub 返回 null）。
     * 认领 stub 成 1 是让变异暴露真实形状：少了比较，这条就会一路走完"认领 → 入队 → 改卡"，
     * 也就是"任何登录用户猜一个 toolCallId 就能替别人点授权、顺带花我们的钱跑一轮模型"。
     */
    @Test
    void 别人的记录按不存在处理且什么都不写() {
        // row.userId=7L（setUp 给的就是这条），点的人换成 8L
        when(pendingMapper.toTerminal(eq(5L), eq(ConfirmStates.ALLOWED), any())).thenReturn(1);

        assertThatThrownBy(() -> service.decide(8L, "call-1", true))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不存在");
        verifyNothingWritten();
    }

    /**
     * 认领之前的状态检查：已经落定的重复提交返回成功，<b>哪怕那张卡片文档已经不在了</b>。
     *
     * <p>提前退出必须排在读卡片之前，否则 {@code AgentConfirmController} 类注释里那句"重复提交同样返回成功"
     * 会在最常见的观察场合（卡片已被删/卡片没落成）变成 404。它只是提前退出，不是幂等门：
     * 真并发仍然靠 {@code toTerminal} 的返回值，那条由 {@link #状态改不动时不入队也不推卡片} 钉。
     */
    @Test
    void 已经终态的行不抛不写不推且卡片消失也一样() {
        row.setStatus(ConfirmStates.ALLOWED);
        stubCardFind(null);

        service.decide(7L, "call-1", true);

        verifyNothingWritten();
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("INFO");
            assertThat(event.getFormattedMessage()).contains("已是终态");
        });
    }

    @Test
    void 卡片没落成的残留行按不存在处理且一个字都不改() {
        // Task 6 的残留形状：账本插成功了、append 抛了，message_id 停在空串。
        // 端上没有卡可点，而它也没有消息 seq 可用来排队——不许为它现编一个排序键。
        row.setMessageId("");

        assertThatThrownBy(() -> service.decide(7L, "call-1", true))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不存在");
        verifyNothingWritten();
    }

    @Test
    void 卡片消息已经不在会话里时同样按不存在处理() {
        stubCardFind(null);

        assertThatThrownBy(() -> service.decide(7L, "call-1", true))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不存在");
        verifyNothingWritten();
    }

    /**
     * 排队键的校验必须在<b>认领之前</b>完成。
     *
     * <p>{@code card.get("seq")} 这一步在 bson 5.8 里是裸转型：seq 缺失就是 NPE。若它发生在
     * {@code toTerminal} 已经认领之后（本条用例 stub 认领成功，就是为了暴露那个形状），留下的是
     * 派发补充 §2 说不能留的那类残留：账本终态、恢复没入队、卡片没改，用户再点一次只在日志里多一行 INFO。
     * {@code readCard} 已经在做"存在性"检查，把 seq 一起认了，就自然走认领<b>之前</b>那条 notFound 分支。
     */
    @Test
    void 卡片没有seq时按不存在处理且不认领() {
        // 一张有内容、有类型、就是没有 seq 的卡片文档
        stubCardFind(new Document("type", "AUTHORIZATION").append("content", CARD_CONTENT));
        when(pendingMapper.toTerminal(eq(5L), eq(ConfirmStates.ALLOWED), any())).thenReturn(1);

        assertThatThrownBy(() -> service.decide(7L, "call-1", true))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不存在");
        verifyNothingWritten();
    }

    /**
     * {@code readCard} 认的是 {@code Number}，所以取排队键也要按 {@code Number} 取。
     *
     * <p>真实卡片由 {@code MessageWriter#append} 写的是 long（BSON Int64，读回 {@code Long}），
     * 但 {@code Document#getLong} 是裸转型：一旦读到 Int32 就又是"认领之后才炸"，
     * 与上一条只是换了个异常而已。
     */
    @Test
    void 卡片seq是整数时也照样按它排队() {
        stubCardFind(new Document("seq", (int) CARD_SEQ)
            .append("type", "AUTHORIZATION").append("content", CARD_CONTENT));
        when(pendingMapper.toTerminal(eq(5L), eq(ConfirmStates.ALLOWED), any())).thenReturn(1);

        service.decide(7L, "call-1", true);

        ArgumentCaptor<AgentTask> captor = ArgumentCaptor.forClass(AgentTask.class);
        verify(taskMapper).insert(captor.capture());
        assertThat(captor.getValue().getSeq()).isEqualTo(CARD_SEQ);
    }

    /**
     * 改卡那一步（事务里最后做的那个 Mongo 写）抛出去就照原样传出去。
     *
     * <p>吞掉它，事务便不再回滚，"认领 + 入队"就此提交出去 —— 那正是本轮要消灭的残留方向。
     * 这条只能钉"没被吞"：回滚本身要真库上的第二次请求才看得见（{@code decide} 上那个
     * {@code @Transactional} 在这层完全不可观察，归 Task 11）。
     */
    @Test
    void 改卡失败时异常原样传出而不被吞掉() {
        when(pendingMapper.toTerminal(eq(5L), eq(ConfirmStates.ALLOWED), any())).thenReturn(1);
        when(messageWriter.updateAndPublish(eq("c1"), eq(CARD_ID), anyString()))
            .thenThrow(new IllegalStateException("会话不存在：c1"));

        assertThatThrownBy(() -> service.decide(7L, "call-1", true))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("会话不存在");
        // 入队确实排在改卡之前：这一步抛出去之后能整体回滚，靠的就是"两件事在同一个事务里"
        verify(taskMapper).insert(any(AgentTask.class));
    }

    @Test
    void 请求体少一个字段时按校验拒绝而不是替用户表态() throws Exception {
        // 原始 boolean 在这里会被 Jackson 补成 false：用户一个字都没写，Agent 的提议却被记成 DENIED
        ConfirmDecisionDTO missingDecision =
            new ObjectMapper().readValue("{\"toolCallId\":\"call-1\"}", ConfirmDecisionDTO.class);
        assertThat(missingDecision.getConfirmed()).as("缺失必须是 null，不是 false").isNull();
        Set<ConstraintViolation<ConfirmDecisionDTO>> violations = VALIDATOR.validate(missingDecision);
        assertThat(violations).singleElement().satisfies(v ->
            assertThat(v.getPropertyPath().toString()).isEqualTo("confirmed"));

        Set<ConstraintViolation<ConfirmDecisionDTO>> noId =
            VALIDATOR.validate(new ObjectMapper().readValue("{\"confirmed\":true}", ConfirmDecisionDTO.class));
        assertThat(noId).singleElement().satisfies(v ->
            assertThat(v.getPropertyPath().toString()).isEqualTo("toolCallId"));
    }

    /** 拒绝得彻底才有意义：状态、卡片、队列三处都不许留下痕迹。 */
    private void verifyNothingWritten() {
        verify(pendingMapper, never()).toTerminal(any(), any(), any());
        verify(messageWriter, never()).updateAndPublish(anyString(), anyString(), anyString());
        verify(taskMapper, never()).insert(any(AgentTask.class));
    }
}
