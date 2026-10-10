package com.virtheart.palink.core.agent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.file.ObjectStore;
import com.virtheart.palink.core.file.StorageProperties;
import com.virtheart.palink.core.model.MessageWriter;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.mapper.AgentTaskMapper;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import com.virtheart.palink.service.impl.ConversationServiceImpl;
import org.apache.ibatis.annotations.Select;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 没人表过态的卡怎么收场：入队前作废 + 到点作废，两条动作都只改两样东西——账本与卡片。
 *
 * <p><b>作废不入队</b>（这条是执行期的裁定，代码里回不去）：Task 3 之后普通回合开始前必清状态槽，
 * 挂起的 ASKING 随新消息那一轮自然失效，恢复任务既不需要也没有可读的挂起态。回收器若入队，
 * 造出的正是 Task 9 实测到的"幽灵回复"（框架把确认信封当空 USER 消息，被批准的调用不跑），
 * 所以每一轮作废都以 {@code verifyNoInteractions(taskMapper)} 收尾：谁往这条路里加回
 * {@code enqueueConfirm} 它就红。
 *
 * <p>两条作废动作各防一件事：
 * <ul>
 *   <li><b>入队前作废</b>是正确性：Task 3 把"带着未决 ASKING 来新回合"改成了<b>静默丢掉未决</b>
 *       （不再是框架抛 {@code IllegalStateException}），不清账本就等于留下一条永远没人应答的授权行；</li>
 *   <li><b>到点作废</b>是收场：用户直接走了的话那张卡会永远挂着"待确认"，而入队前作废只在
 *       "他下次说话"时才跑，那可能是一周以后。</li>
 * </ul>
 *
 * <p>残留行的三种形状各有一条用例（{@link ConfirmService#openCard} 落得出来）：
 * {@code message_id} 停在空串（卡片压根没落成）、卡片消息已不在会话里、卡片带不出数字 {@code seq}。
 * 三种都只翻账本，绝不去改一条读不到的消息——那种行没有可点的卡，改它只会把整轮清扫带走。
 *
 * <p>这里<b>钉不住</b>的三件事记在 Task 11 的账上：①{@code selectExpiredPending} 那条 SQL 在真库上
 * 选的到底是不是"过期且仍 PENDING"的行（mock 不渲染 SQL，本类只钉"阈值由 Java 侧传进去、SQL 文本里
 * 没有数据库时钟"这两半）；②{@code DATETIME(3)} 存进去再取出来后过期判定是否仍成立（时区口径见
 * {@link ConfirmService#expireStale} 与 {@link ConfirmReaper#sweep()} 的注释）；
 * ③<b>{@code expireStale} 那一问里不许有过期时刻</b>——它按<b>会话</b>收，回收器才按 {@code expires_at}
 * 收，两把刀不许互换。这一条本类<b>试过并且确认钉不住</b>：{@code selectList} 是桩，"没到点的行也被作废"
 * 这种用例里返回值是测试自己给的，证不了谓词；而去问递进去的那个 {@code LambdaQueryWrapper} 时，
 * 列名要 {@code getSqlSegment()}（抛 {@code can not find lambda cache}，本计划第四次撞同一面墙），
 * 连绑定值都拿不到（接手者实测 {@code getParamNameValuePairs()} 返回空集合——MP 3.5.17 的值也是惰性装填）。
 * 真库那侧的写法：种一行 {@code expires_at = now + 29min} 的 {@code PENDING}，发一条新消息，
 * 断言它照样被翻成 {@code EXPIRED}。
 */
class ConfirmExpiryTest {

    /** 合法 ObjectId 串：账本里非空的 message_id 都长这样（openCard 回填的就是 hexString）。 */
    private static final String CARD_ID = "507f1f77bcf86cd799439012";

    private static final String CONVERSATION_ID = "6712a3b4c5d6e7f8a9b0c1d2";

    /**
     * 卡片当时的 content：作废只许改 status，fields 那份旧值快照是用户点头时看到的东西
     * （{@code decide} 同一口径，Task 8 的裁定）。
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

    private PendingConfirmMapper pendingMapper;
    private AgentTaskMapper taskMapper;
    private MessageWriter messageWriter;
    private ConfirmService service;
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final ListAppender<ILoggingEvent> reaperLogs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        pendingMapper = mock(PendingConfirmMapper.class);
        taskMapper = mock(AgentTaskMapper.class);
        messageWriter = mock(MessageWriter.class);
        service = new ConfirmService(pendingMapper, messageWriter, new TaskQueue(taskMapper));
        attach(logs, ConfirmService.class);
        // 回收器的 WARN 也要接住：断言要看它，而控制台不该因为一条<b>故意的</b>失败路径多出一次堆栈
        attach(reaperLogs, ConfirmReaper.class);
    }

    @AfterEach
    void tearDown() {
        detach(logs, ConfirmService.class);
        detach(reaperLogs, ConfirmReaper.class);
    }

    private static void attach(ListAppender<ILoggingEvent> appender, Class<?> owner) {
        appender.start();
        Logger logger = logger(owner);
        logger.addAppender(appender);
        logger.setAdditive(false);
    }

    private static void detach(ListAppender<ILoggingEvent> appender, Class<?> owner) {
        Logger logger = logger(owner);
        logger.detachAppender(appender);
        logger.setAdditive(true);
        appender.stop();
    }

    private static Logger logger(Class<?> owner) {
        return (Logger) LoggerFactory.getLogger(owner);
    }

    /**
     * 一条过期且仍 PENDING 的账本行。
     *
     * <p>{@code message_id} 用 {@link ObjectId} 现生成而不是拼字符串：{@code readCard} 的第一道门是
     * {@code ObjectId.isValid}（24 位十六进制），拼出来的串位数为 25 时会在那道门外就被挡掉，
     * "卡片读不回来"那两条用例会因为<b>错误的原因</b>通过（根本没去 Mongo 查一次）。
     */
    private static PendingConfirm row(long id) {
        PendingConfirm row = new PendingConfirm();
        row.setId(id);
        row.setUserId(7L);
        row.setAgentId(1L);
        row.setConversationId("c1");
        row.setToolCallId("call-" + id);
        row.setStatus(ConfirmStates.PENDING);
        row.setMessageId(new ObjectId().toHexString());
        row.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        return row;
    }

    /** 把 {@code messageWriter.messages().find(...).first()} 这条路钉成"卡片读得回来/读不回来"。 */
    @SuppressWarnings("unchecked")
    private void stubCardFind(Document found) {
        MongoCollection<Document> messages = mock(MongoCollection.class);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(messageWriter.messages()).thenReturn(messages);
        when(messages.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(found);
    }

    private static Document cardDocument() {
        return new Document("seq", 9L)
            .append("type", "AUTHORIZATION")
            .append("content", CARD_CONTENT);
    }

    @Test
    void 会话里每条未决都翻成EXPIRED并各置灰一张卡() {
        PendingConfirm first = row(1L);
        PendingConfirm second = row(2L);
        when(pendingMapper.selectList(any())).thenReturn(List.of(first, second));
        when(pendingMapper.toTerminal(any(), eq(ConfirmStates.EXPIRED), any())).thenReturn(1);
        stubCardFind(cardDocument());

        assertThat(service.expireStale("c1", 7L)).isEqualTo(2);

        // 两张卡各自置灰，状态换成 EXPIRED 而 fields 一个字没动
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageWriter).updateAndPublish(eq("c1"), eq(first.getMessageId()), content.capture());
        verify(messageWriter).updateAndPublish(eq("c1"), eq(second.getMessageId()), content.capture());
        for (String each : content.getAllValues()) {
            JSONObject card = JSONUtil.parseObj(each);
            assertThat(card.getStr("status")).isEqualTo(ConfirmStates.EXPIRED);
            assertThat(card.keySet()).containsExactlyInAnyOrder("toolCallId", "toolName", "title", "status", "fields");
            assertThat(card.getJSONArray("fields").getJSONObject(0).getStr("oldValue")).isEqualTo("25");
        }
        // 作废不入队：钉的是"回收器与入队前作废都不造恢复任务"。这条不许换成松一点的 verify——
        // 入队一次就是让框架再跑一轮模型，而恢复回合读不到 ASKING 态（Task 9 实测的幽灵回复）。
        verifyNoInteractions(taskMapper);
    }

    @Test
    void 卡片没落成的行只翻账本不去改一条不存在的消息() {
        // Task 6 的残留形状：账本插成功、append 抛，message_id 停在空串。这种行没有可改的消息。
        PendingConfirm blank = row(3L);
        blank.setMessageId("");
        when(pendingMapper.selectList(any())).thenReturn(List.of(blank));
        when(pendingMapper.toTerminal(eq(3L), eq(ConfirmStates.EXPIRED), any())).thenReturn(1);

        assertThat(service.expireStale("c1", 7L)).isEqualTo(1);

        // 连"读卡片"那一步都不许发生：短路排在读之前
        verifyNoInteractions(messageWriter);
        // 也不许走"卡片读不回来"那一支：空串是 openCard 已知并写明过的形状，
        // 那句 INFO 说的是"界面会留一张假待确认的卡"，而空串行压根没有卡
        assertThat(logs.list).isEmpty();
        verifyNoInteractions(taskMapper);
    }

    @Test
    void 卡片消息不见了时只翻账本并留下一行INFO() {
        // message_id 是个合法 id，但那条文档已经不在会话里（或集合被换过）。
        // 账本照样作废——作废不需要卡片可读，只需要那个 CAS。
        when(pendingMapper.selectList(any())).thenReturn(List.of(row(4L)));
        when(pendingMapper.toTerminal(eq(4L), eq(ConfirmStates.EXPIRED), any())).thenReturn(1);
        stubCardFind(null);

        assertThat(service.expireStale("c1", 7L)).isEqualTo(1);

        // 确实去过 Mongo 那一趟（而不是被 ObjectId.isValid 那道门挡在外面）：两条 null 的来源要分得开
        verify(messageWriter).messages();
        verify(messageWriter, never()).updateAndPublish(anyString(), anyString(), anyString());
        verifyNoInteractions(taskMapper);
        // 界面会留一张显示"待确认"的死卡，这行 INFO 是唯一说得清这件事的地方
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("INFO");
            assertThat(event.getFormattedMessage()).contains("没能置灰");
        });
    }

    @Test
    void 卡片带不出seq时只翻账本并留下一行INFO() {
        // readCard 认的是"能当排队键的卡片"（seq 必须是 Number，Task 8 为了恢复入队加的），
        // 作废用不上那个键：不能因为读卡片这一步返回 null 就不作废这一行。
        // 口径按派发补充 §2：读到 null 一律只翻账本 + 留 INFO，不另开一条"能作废"的判据。
        stubCardFind(new Document("type", "AUTHORIZATION").append("content", CARD_CONTENT));
        when(pendingMapper.selectList(any())).thenReturn(List.of(row(5L)));
        when(pendingMapper.toTerminal(eq(5L), eq(ConfirmStates.EXPIRED), any())).thenReturn(1);

        assertThat(service.expireStale("c1", 7L)).isEqualTo(1);

        // 卡片文档读回来了（去 Mongo 那一趟发生了），只是它带不出排队键——这种行只翻账本
        verify(messageWriter).messages();
        verify(messageWriter, never()).updateAndPublish(anyString(), anyString(), anyString());
        verifyNoInteractions(taskMapper);
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("INFO");
            assertThat(event.getFormattedMessage()).contains("没能置灰");
        });
    }

    @Test
    void 抢不过表态时跳过这一条继续下一条() {
        PendingConfirm loser = row(1L);
        PendingConfirm winner = row(2L);
        when(pendingMapper.selectList(any())).thenReturn(List.of(loser, winner));
        // 第一条恰好被用户同时点了：toTerminal 的 status='PENDING' 前置条件让它落 0 行
        when(pendingMapper.toTerminal(eq(1L), eq(ConfirmStates.EXPIRED), any())).thenReturn(0);
        when(pendingMapper.toTerminal(eq(2L), eq(ConfirmStates.EXPIRED), any())).thenReturn(1);
        stubCardFind(cardDocument());

        assertThat(service.expireStale("c1", 7L)).isEqualTo(1);

        // 输的那条一个字都不许碰：它已经是 ALLOWED/DENIED，把它的卡改成 EXPIRED 就是说谎
        verify(messageWriter, never()).updateAndPublish(eq("c1"), eq(loser.getMessageId()), anyString());
        verify(messageWriter, times(1)).updateAndPublish(eq("c1"), eq(winner.getMessageId()), anyString());
        verifyNoInteractions(taskMapper);
    }

    @Test
    void 没有未决时什么都不做() {
        when(pendingMapper.selectList(any())).thenReturn(List.of());

        assertThat(service.expireStale("c1", 7L)).isZero();

        verify(pendingMapper, never()).toTerminal(any(), any(), any());
        verifyNoInteractions(messageWriter);
        verifyNoInteractions(taskMapper);
    }

    /**
     * 两个回收器（两个服务实例）同时扫同一行：{@code toTerminal} 是带 {@code status='PENDING'}
     * 前置条件的 CAS，谁落 1 行谁动作，另一边整组跳过。用两次调用模拟，不起线程。
     */
    @Test
    void 两轮作废扫同一行只有一边有动作() {
        PendingConfirm contested = row(6L);
        when(pendingMapper.selectList(any())).thenReturn(List.of(contested));
        when(pendingMapper.toTerminal(eq(6L), eq(ConfirmStates.EXPIRED), any())).thenReturn(1, 0);
        stubCardFind(cardDocument());

        assertThat(service.expireStale("c1", 7L)).isEqualTo(1);
        assertThat(service.expireStale("c1", 7L)).isZero();

        verify(messageWriter, times(1)).updateAndPublish(eq("c1"), eq(contested.getMessageId()), anyString());
        verifyNoInteractions(taskMapper);
    }

    @Test
    void 回收器把Java侧的现在递给查询而SQL里不出现数据库时钟() throws Exception {
        ConfirmReaper reaper = new ConfirmReaper(pendingMapper, mock(ConfirmService.class));
        when(pendingMapper.selectExpiredPending(any())).thenReturn(List.of());
        LocalDateTime before = LocalDateTime.now();

        reaper.sweep();

        ArgumentCaptor<LocalDateTime> now = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(pendingMapper).selectExpiredPending(now.capture());
        // 阈值是<b>传进去的参数</b>，不是 SQL 里的 NOW(3)：账本写 expires_at 用的是 Java 侧
        // LocalDateTime.now()（openCard），比较值也必须是同一个时钟，否则就是两个时钟比大小，
        // 而那件事在 mock 全绿的套件里完全看不见（派发补充 §1）。
        assertThat(now.getValue()).isBetween(before, LocalDateTime.now().plusSeconds(1));

        Select select = PendingConfirmMapper.class
            .getMethod("selectExpiredPending", LocalDateTime.class).getAnnotation(Select.class);
        assertThat(select).isNotNull();
        String sql = String.join(" ", select.value());
        assertThat(sql).contains("expires_at < #{now}").contains("status = 'PENDING'").contains("deleted = 0");
        assertThat(sql).doesNotContain("NOW(");
    }

    @Test
    void 回收器里一行失败不带走其余行() {
        ConfirmService confirmService = mock(ConfirmService.class);
        ConfirmReaper reaper = new ConfirmReaper(pendingMapper, confirmService);
        PendingConfirm first = row(7L);
        PendingConfirm second = row(8L);
        second.setConversationId("c2");
        second.setUserId(8L);
        when(pendingMapper.selectExpiredPending(any())).thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("会话不存在：c1")).when(confirmService).expireStale("c1", 7L);

        reaper.sweep();

        // 一组失败只让那一组空转，其余照旧叫到：下一轮按各自的 expires_at 再兜住还没动过的行
        verify(confirmService, times(1)).expireStale("c1", 7L);
        verify(confirmService, times(1)).expireStale("c2", 8L);
        // 这一行 WARN 是唯一能认出"回收器跳过了一组"的痕迹，它不在日志里就等于事后查不到
        assertThat(reaperLogs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("WARN");
            assertThat(event.getFormattedMessage()).contains("本轮跳过这一组");
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
        });
    }

    /**
     * 入队点那条护栏：普通回合入队之前必须先作废这条会话的未决。
     *
     * <p>顺序反了就是"用户发了条新消息，结果这一条和上一条都跑不了"——Task 3 之后普通回合会静默丢掉
     * 未决 ASKING，账本上那条 PENDING 就永远没人应答了。全仓 {@code TaskQueue#enqueue} 只有这一个调用点
     * （{@code enqueueConfirm} 只有 {@code decide} 一个，而它不属"普通回合"），所以钉这一处就够；
     * {@code TaskTrigger.TIMER} / {@code WEBHOOK} 目前没有入队点，将来落地时必须照这一条接。
     */
    @Test
    void 新消息入队之前先把这条会话的未决作废() {
        MessageWriter writer = mock(MessageWriter.class);
        TaskQueue queue = mock(TaskQueue.class);
        ConfirmService confirmService = mock(ConfirmService.class);
        @SuppressWarnings("unchecked")
        MongoCollection<Document> conversations = mock(MongoCollection.class);
        @SuppressWarnings("unchecked")
        FindIterable<Document> iterable = mock(FindIterable.class);
        MongoDatabase database = mock(MongoDatabase.class);
        when(writer.database()).thenReturn(database);
        when(database.getCollection(MessageWriter.CONVERSATIONS)).thenReturn(conversations);
        when(conversations.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(new Document("_id", new ObjectId(CONVERSATION_ID))
            .append("agentId", 1L).append("userId", 7L));
        when(writer.append(eq(CONVERSATION_ID), eq("USER"), eq(7L), eq("TEXT"), anyString(), eq("FINAL")))
            .thenReturn(new Document("_id", new ObjectId(CARD_ID))
                .append("conversationId", new ObjectId(CONVERSATION_ID))
                .append("seq", 12L).append("senderType", "USER").append("senderId", 7L)
                .append("type", "TEXT").append("content", "你好").append("status", "FINAL"));

        ConversationServiceImpl conversationService = new ConversationServiceImpl(writer, mock(AgentMapper.class),
            queue, confirmService, mock(AvatarView.class), mock(ObjectStore.class),
            mock(StorageProperties.class));
        conversationService.appendUserMessage(7L, CONVERSATION_ID, "TEXT", "你好");

        InOrder ordered = inOrder(confirmService, queue);
        ordered.verify(confirmService).expireStale(CONVERSATION_ID, 7L);
        ordered.verify(queue).enqueue(1L, 7L, CONVERSATION_ID, 12L);
    }
}
