package com.virtheart.palink.core.model;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.virtheart.palink.core.realtime.RealtimeEvent;
import com.virtheart.palink.core.realtime.RealtimePublisher;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发布钩子的两条行为（口径与 {@code MessageWriter} 的类注释同一份：spec §3.3 的发布点在这个类里——
 * 新消息由 {@code append} 发 {@code message.created}，改一条已存在的消息由 {@code updateAndPublish}
 * 发 {@code message.updated}；"append 是唯一发布点"是 Task 7 之前的旧说法，留着就是注释说谎）：
 * ① 正常路径——落库成功 ⇒ 恰一条对应事件，字段取自会话文档与那一份 digest（append）
 *    或改完之后那一份文档（updateAndPublish）；
 * ② 推送口抛异常——返回值、落库、调用方都不受任何影响；两条路径各钉一条，
 *    共用 {@code publishQuietly} 这个事实必须由两边各自挡住，否则只测 append 那半等于
 *    update 那半没门（spec §6 明写"落库成功才推、推失败不影响落库"）。
 *
 * <p>{@code updateAndPublish}（Task 7：改一条已存在的消息）的七条：
 * ① 改的就是按 {@code _id} 定位的那一条，并推恰一条 {@code message.updated}，
 *    {@code seq}/{@code type} 取自 findOneAndUpdate 的 AFTER 文档；
 * ② 会话集合<b>一个写方法都不许碰到</b>——会话行只被读一次（取 userId），
 *    顺手 $inc 一个 nextSeq 等于给会话插入一条并不存在的消息；
 * ③ 消息不存在 ⇒ 抛；④ 会话不存在 ⇒ 也抛，而且<b>抛在改消息之前</b>：
 *    卡已改而没人被叫醒是最难查的半状态，这条路径宁可什么都不改；
 * ⑤ 推失败 ⇒ 照 ② 那条的口径，改消息这一侧不受影响；
 * ⑥⑦ {@code messageId}／{@code conversationId} 空白或不是合法 ObjectId ⇒ 按"那一头不存在"报，
 *    而不是让 {@code new ObjectId("")} 先抛 {@code IllegalArgumentException: state error}
 *    （{@code message_id} 按设计可以是空串，见 {@code ConfirmService} 卡片没落成的那类行）。
 *
 * <p>替身口径：手动构造 {@code MessageWriter}（mongoClient=null）并以匿名子类覆写
 * {@code conversations()/messages()} 两个公开访问口——本仓没有可用的 Mongo 测试面，
 * 不为此新起第二套（真链路由 T4 门控真跑覆盖）；{@code resolveDatabaseName} 是
 * {@code @PostConstruct}，手造实例永不走它，也就永不碰 URI 与任何外部资源。
 *
 * <p>断言一律落在<b>生产代码真造出来的东西</b>上：返回的文档、{@link RecordingPublisher} 收到的事件、
 * 交给集合的那份 Bson——不是落在"桩被交代返回了什么"上。"改完之后库里那条真的变了""会话文档一个字段
 * 都没动"这两件事替身验不了，归 {@code MessageWriterLiveTest} 的真 Mongo 门控用例（fix round 1 起它住在那儿，
 * 写入落一次性库 {@code cue_probe_t7}；{@code RealtimeLiveTest} 回到只跑 WS 探针、零写入）。
 */
class MessageWriterRealtimeTest {

    private static final String CONVERSATION_ID = "66f0c0ffee66f0c0ffee0011";
    private static final String MESSAGE_ID = "66f0c0ffee66f0c0ffee0022";
    private static final long USER_ID = 7L;
    private static final long AGENT_ID = 11L;

    @SuppressWarnings("unchecked")
    private final MongoCollection<Document> conversations = mock(MongoCollection.class);

    @SuppressWarnings("unchecked")
    private final MongoCollection<Document> messages = mock(MongoCollection.class);

    private final RecordingPublisher publisher = new RecordingPublisher();

    /**
     * 隔离用例会按设计触发 {@code publishQuietly} 的带栈 warn：收进内存，裸跑输出保持干净
     * （9 处既有先例的同一做法），同时把"恰好一条 WARN"钉成断言——"不影响落库"不等于无声无息。
     */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void setUp() {
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);     // 只收进内存里的列表，不把带栈的 warn 刷进裸跑输出
    }

    @AfterEach
    void tearDown() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(MessageWriter.class);
    }

    @Test
    void append成功后发布一条messageCreated且字段与会话行一致() {
        // 长且带换行的内容：逼 digest 真的截断并按规则压掉换行，而不是把原文/另一套换算塞进事件
        String content = "第一行\n" + "长内容".repeat(40);
        stubConversation(43L);

        long before = System.currentTimeMillis();
        Document doc = writerWith(publisher).append(CONVERSATION_ID, "USER", USER_ID, "TEXT", content, "FINAL");
        long after = System.currentTimeMillis();

        assertThat(doc.getLong("seq")).isEqualTo(42L);
        assertThat(publisher.userId).as("消息推给会话行的 userId（人等的是自己的叫醒）").isEqualTo(USER_ID);

        assertThat(publisher.events).as("append 一次 = 一条 message.created，不多不少").hasSize(1);
        RealtimeEvent event = publisher.events.get(0);
        assertThat(event.type()).isEqualTo("message.created");
        Map<String, Object> data = event.data();
        assertThat(data.get("conversationId")).isEqualTo(CONVERSATION_ID);
        assertThat(data.get("seq")).as("事件 seq 与返回文档的 seq 一致（列表 patch 的游标就是它）").isEqualTo(42L);
        assertThat(data.get("agentId")).as("agentId 从会话文档上取，客户端据此定位是哪个 Agent").isEqualTo(AGENT_ID);
        assertThat(data.get("senderType")).as("原样透传").isEqualTo("USER");
        assertThat(data.get("type")).isEqualTo("TEXT");
        assertThat(((Number) data.get("lastMessageAt")).longValue())
            .as("epoch 毫秒：落在 append 前后之间（不是秒、不是格式化时间）")
            .isBetween(before, after);

        // digest 必须复用写进会话行的那一份：从 findOneAndUpdate 的 $set 里把 lastDigest 抠出来，逐一对照
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<FindOneAndUpdateOptions> options = ArgumentCaptor.forClass(FindOneAndUpdateOptions.class);
        verify(conversations).findOneAndUpdate(any(Bson.class), update.capture(), options.capture());
        assertThat(options.getValue().getReturnDocument())
            .as("必须是 AFTER：事件的 userId/agentId/seq 全从那版 post-image 上取，改回 BEFORE 事件字段就全 null 了")
            .isEqualTo(ReturnDocument.AFTER);
        String storedDigest = storedLastDigest(update.getValue());
        assertThat(data.get("digest"))
            .as("事件 digest 与写进会话行的 lastDigest 必须是同一份——两处各自换算就是两套截断规则在等漂移")
            .isEqualTo(storedDigest);
        assertThat(storedDigest)
            .as("长内容/换行确实走到了 digest()：换行压成空格、长度封顶（60 字符 + '...'）")
            .doesNotContain("\n")
            .hasSizeLessThanOrEqualTo(63)
            .startsWith("第一行 ");
    }

    @Test
    void 发布抛异常不影响消息落库与返回的seq() {
        stubConversation(8L);
        RealtimePublisher exploding = explodingPublisher();

        AtomicReference<Document> returned = new AtomicReference<>();
        assertThatCode(() -> returned.set(
            writerWith(exploding).append(CONVERSATION_ID, "AGENT", AGENT_ID, "TEXT", "回复到达", "FINAL")))
            .as("推送口炸了不许上抛：落库正确性不归推送层管，本类自己兜底而不是赌实现方的自觉")
            .doesNotThrowAnyException();

        assertThat(returned.get()).as("append 照常返回落库后的文档").isNotNull();
        assertThat(returned.get().getLong("seq")).isEqualTo(7L);

        ArgumentCaptor<Document> inserted = ArgumentCaptor.forClass(Document.class);
        verify(messages).insertOne(inserted.capture());
        assertThat(inserted.getValue().getLong("seq")).as("消息照常落库，seq 是会话文档分配的号").isEqualTo(7L);
        assertThat(inserted.getValue().getString("content")).isEqualTo("回复到达");

        assertThat(logs.list)
            .filteredOn(event -> event.getLevel() == Level.WARN)
            .as("发布失败必须留下恰好一条 WARN：失败信号不吞掉、也不重复刷屏（测试输出改由内存捕获）")
            .singleElement()
            .satisfies(event -> {
                // startsWith 而不是 contains：旧文案"新消息事件推送失败"里就含着"消息事件推送失败"，
                // 用 contains 的话这条断言在改文案前后都绿——那等于没钉住任何东西。
                assertThat(event.getFormattedMessage()).startsWith("消息事件推送失败").contains("user=7");
                assertThat(event.getThrowableProxy()).isInstanceOf(ThrowableProxy.class);
            });
    }

    /**
     * spec §6 的另外那半（Task 7 fix round 1 补的覆盖）：<b>推失败不影响改消息</b>。
     *
     * <p>此前四条 {@code updateAndPublish} 用例用的都是永不抛的 {@link RecordingPublisher}，
     * "推失败"只在 append 路径上有测试。行为本身是对的（两条路径共用 {@code publishQuietly}），
     * 但没东西挡住将来有人把这里改成直接调 {@code realtimePublisher.publish}、或把发布挪出 guard——
     * 那正是"卡已经改完了，调用方却因为推送抖动拿到一个异常"的组合，端上会以为这次同意没成功。
     */
    @Test
    void 发布抛异常不影响改消息与返回的文档() {
        String content = "{\"status\":\"ALLOWED\"}";
        stubConversationRead(new Document("userId", USER_ID));
        Document afterImage = new Document("_id", new ObjectId(MESSAGE_ID))
            .append("seq", 8L)
            .append("type", "AUTHORIZATION")
            .append("content", content);
        stubMessageAfterImage(afterImage);

        AtomicReference<Document> returned = new AtomicReference<>();
        assertThatCode(() -> returned.set(
            writerWith(explodingPublisher()).updateAndPublish(CONVERSATION_ID, MESSAGE_ID, content)))
            .as("改消息这条路径同样由本类兜住推送失败：推不出去不等于这次修改失败")
            .doesNotThrowAnyException();

        assertThat(returned.get())
            .as("返回的还是那条 after-image：Task 8 要从它身上取 seq/type 并按 id 排队入队，推送抖动不许把它换成异常")
            .isSameAs(afterImage);

        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(messages).findOneAndUpdate(any(Bson.class), update.capture(), any(FindOneAndUpdateOptions.class));
        assertThat(update.getValue().toBsonDocument().getDocument("$set").getString("content").getValue())
            .as("交给集合的 content 就是新那一份：不许因为推失败就少写或回滚")
            .isEqualTo(content);

        assertThat(logs.list)
            .filteredOn(event -> event.getLevel() == Level.WARN)
            .as("恰好一条 WARN——失败信号不吞掉，也不因为共用一个兜底就刷成两条")
            .singleElement()
            .satisfies(event -> {
                assertThat(event.getFormattedMessage())
                    .as("这条 WARN 得说清炸的是哪一类事件：type=message.updated 认不出来就等于两条路径共用一句没法定位的话")
                    .startsWith("消息事件推送失败")
                    .contains("user=7", "type=message.updated");
                assertThat(event.getThrowableProxy()).isInstanceOf(ThrowableProxy.class);
            });
    }

    /**
     * 空白/非法的 {@code messageId} 走"消息不存在"那条文案，而不是 {@code new ObjectId("")} 的
     * {@code IllegalArgumentException: state error}（Task 7 fix round 1，Minor 7）。
     *
     * <p>这不是臆造的入参：{@code cue_pending_confirm.message_id} 按设计可以是空串（卡片没落成的那类行
     * 由 T10 按 TTL 收），拿这种行去调本方法就是现状里那句谁也看不懂的 "state error"——
     * 与派发补充 §4"两次抛各自说清是什么不见了"直接对着干。
     */
    @Test
    void 空白或非法的messageId按消息不存在报而不是ObjectId自爆() {
        stubConversationRead(new Document("userId", USER_ID));
        // 桩给的是"改得到"的文档：红的时候这里连调用都发不出去，绿了才证明报错来自 guard 而不是过滤器
        stubMessageAfterImage(new Document("_id", new ObjectId(MESSAGE_ID)).append("seq", 8L)
            .append("type", "AUTHORIZATION").append("content", "{}"));

        assertThatThrownBy(() -> writerWith(publisher).updateAndPublish(CONVERSATION_ID, "", "{\"status\":\"ALLOWED\"}"))
            .as("空串 messageId：要的是说清少了什么的那条 IllegalStateException")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("消息不存在")
            .hasMessageContaining("改不了");
        assertThatThrownBy(() -> writerWith(publisher)
            .updateAndPublish(CONVERSATION_ID, "not-an-object-id", "{\"status\":\"ALLOWED\"}"))
            .as("非 24 位十六进制的 messageId 同一口径：那一头不存在，不是参数格式错误那种自爆")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("消息不存在");

        assertThat(publisher.events).as("两次都没改成，就没有事件可推").isEmpty();
        verify(messages, never()).findOneAndUpdate(any(Bson.class), any(Bson.class),
            any(FindOneAndUpdateOptions.class));
    }

    /**
     * 会话 id 空白/非法 ⇒ 按"会话不存在"报（与 {@link #空白或非法的messageId按消息不存在报而不是ObjectId自爆}
     * 同一个 guard，只是那一头换成会话），而且<b>消息一个字都没改</b>：
     * 顺序纪律（先读会话再改消息）不许因为 id 不合法就退化成"跳过会话读、直接改消息"。
     */
    @Test
    void 空白或非法的conversationId按会话不存在报且一个字都没改() {
        stubConversationRead(new Document("userId", USER_ID));
        stubMessageAfterImage(new Document("_id", new ObjectId(MESSAGE_ID)).append("seq", 8L)
            .append("type", "AUTHORIZATION").append("content", "{}"));

        assertThatThrownBy(() -> writerWith(publisher).updateAndPublish("", MESSAGE_ID, "{\"status\":\"ALLOWED\"}"))
            .as("空串 conversationId 同样是 IllegalStateException(\"会话不存在：\")，不是 state error")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("会话不存在");
        assertThatThrownBy(() -> writerWith(publisher)
            .updateAndPublish("no-such-id", MESSAGE_ID, "{\"status\":\"ALLOWED\"}"))
            .as("非法会话 id 不许被当成\"归属拿不到就不推\"的静默路径")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("会话不存在");

        assertThat(publisher.events).as("抛了就没有事件可推").isEmpty();
        verify(messages, never()).findOneAndUpdate(any(Bson.class), any(Bson.class),
            any(FindOneAndUpdateOptions.class));
    }

    @Test
    void updateAndPublish改的就是那一条并且推一条message_updated() {
        String content = "{\"status\":\"ALLOWED\"}";
        // 事件的 seq/type 只能来自 findOneAndUpdate 的 AFTER 文档，所以两份替身分开桩：
        // 会话的读给出归属（userId），消息的写给出改完之后那一份
        stubConversationRead(new Document("userId", USER_ID));
        Document afterImage = new Document("_id", new ObjectId(MESSAGE_ID))
            .append("seq", 8L)
            .append("type", "AUTHORIZATION")
            .append("content", content);
        stubMessageAfterImage(afterImage);

        long before = System.currentTimeMillis();
        Document updated = writerWith(publisher).updateAndPublish(CONVERSATION_ID, MESSAGE_ID, content);
        long after = System.currentTimeMillis();

        assertThat(updated).as("返回的就是那条消息的 post-image：Task 8 要从它身上取 seq 与 type，还要按 id 排队入队")
            .isSameAs(afterImage);

        assertThat(publisher.events).as("改一条 = 一条 message.updated，不多不少").hasSize(1);
        assertThat(publisher.userId).as("事件推给会话行的 userId：这条路径不写会话行，userId 只能读出来")
            .isEqualTo(USER_ID);
        RealtimeEvent event = publisher.events.get(0);
        assertThat(event.type()).isEqualTo("message.updated");
        Map<String, Object> data = event.data();
        assertThat(data.get("conversationId")).isEqualTo(CONVERSATION_ID);
        assertThat(data.get("messageId")).as("端上按它整体替换那一张卡").isEqualTo(MESSAGE_ID);
        assertThat(data.get("seq")).as("seq 取自 post-image（端上据此判断要不要重取整页）").isEqualTo(8L);
        assertThat(data.get("type")).as("类型与创建时同一个值").isEqualTo("AUTHORIZATION");
        assertThat(data.get("content")).as("整份新 content，不是字段补丁").isEqualTo(content);
        assertThat(((Number) data.get("updatedAt")).longValue())
            .as("epoch 毫秒：落在调用前后之间（不是秒、不是格式化时间）")
            .isBetween(before, after);

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(messages).findOneAndUpdate(filter.capture(), any(Bson.class), any(FindOneAndUpdateOptions.class));
        assertThat(filter.getValue().toBsonDocument())
            .as("定位的就是 _id 那一条：换成按 conversationId 筛，等于把整个会话的消息一起改")
            .isEqualTo(eq("_id", new ObjectId(MESSAGE_ID)).toBsonDocument());
    }

    @Test
    void 改消息不碰会话行的取号与摘要() {
        String content = "{\"s\":1}";
        stubConversationRead(new Document("userId", USER_ID));
        stubMessageAfterImage(new Document("_id", new ObjectId(MESSAGE_ID))
            .append("seq", 8L).append("type", "AUTHORIZATION").append("content", content));

        writerWith(publisher).updateAndPublish(CONVERSATION_ID, MESSAGE_ID, content);

        // 会话集合被读恰好一次（取 userId），除此之外一个写方法都不许碰到。
        // 这一次读是设计如此、不是漏优化：append 的 userId 是从它自己那次 findOneAndUpdate 的
        // post-image 顺手拿的，而这里根本不写会话行，所以只能自己读——别为此去改 append，
        // 也别给消息文档加 userId 字段（那是别的任务的树）。
        verify(conversations, times(1)).find(any(Bson.class));
        verify(conversations, never()).findOneAndUpdate(any(Bson.class), any(Bson.class),
            any(FindOneAndUpdateOptions.class));
        verify(conversations, never()).updateOne(any(Bson.class), any(Bson.class));
        verify(conversations, never()).updateMany(any(Bson.class), any(Bson.class));
        verify(conversations, never()).replaceOne(any(Bson.class), any(Document.class));

        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<FindOneAndUpdateOptions> options = ArgumentCaptor.forClass(FindOneAndUpdateOptions.class);
        verify(messages).findOneAndUpdate(any(Bson.class), update.capture(), options.capture());
        BsonDocument rendered = update.getValue().toBsonDocument();
        assertThat(rendered.keySet())
            .as("只有 $set：往这条路径上加 inc(nextSeq,1) 等于给会话插入一条并不存在的消息")
            .containsExactly("$set");
        assertThat(rendered.getDocument("$set").keySet())
            .as("改的两样都是消息自己的字段")
            .containsExactlyInAnyOrder("content", "updateTime");
        assertThat(options.getValue().getReturnDocument())
            .as("必须是 AFTER：事件的 seq/type 与交回给 Task 8 的返回文档全指着改完之后那一份")
            .isEqualTo(ReturnDocument.AFTER);
    }

    @Test
    void 消息不存在时抛而不推事件() {
        stubConversationRead(new Document("userId", USER_ID));   // 会话在，才轮到问消息在不在
        stubMessageAfterImage(null);                             // findOneAndUpdate 匹配不到就是返回 null

        assertThatThrownBy(() -> writerWith(publisher).updateAndPublish(CONVERSATION_ID, MESSAGE_ID, "{}"))
            .as("账本指向的消息已经不在了：要的是一条说清少了什么的错，不是安静地推一条空事件")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("消息不存在")
            .hasMessageContaining(MESSAGE_ID);

        assertThat(publisher.events).as("没改成就没有事件可推").isEmpty();
    }

    @Test
    void 会话不存在时先抛而消息一个字都没改() {
        stubConversationRead(null);

        assertThatThrownBy(() -> writerWith(publisher).updateAndPublish(CONVERSATION_ID, MESSAGE_ID,
            "{\"status\":\"ALLOWED\"}"))
            .as("照 append 的同样纪律：会话不见了就抛，不静默不发事件——卡已改而没人被叫醒是最难查的那种错")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("会话不存在")
            .hasMessageContaining(CONVERSATION_ID);

        assertThat(publisher.events).as("抛了就没有事件可推").isEmpty();
        verify(messages, never()).findOneAndUpdate(any(Bson.class), any(Bson.class),
            any(FindOneAndUpdateOptions.class));
    }

    private MessageWriter writerWith(RealtimePublisher realtimePublisher) {
        return new MessageWriter(null, realtimePublisher) {
            @Override
            public MongoCollection<Document> conversations() {
                return conversations;
            }

            @Override
            public MongoCollection<Document> messages() {
                return messages;
            }
        };
    }

    /**
     * 一调用就炸的发布口：两条"推失败"用例（append 与 updateAndPublish）共用这一个形状——
     * 它们要验的是同一个兜底（{@code publishQuietly}），换个事件名不该多出第二套断言。
     */
    private static RealtimePublisher explodingPublisher() {
        return new RealtimePublisher() {
            @Override
            public void publish(long userId, RealtimeEvent event) {
                throw new RuntimeException("推送口炸了");
            }

            @Override
            public boolean isOnline(long userId) {
                return false;
            }
        };
    }

    /** 会话 post-image：findOneAndUpdate 的 AFTER 返回，本就带着 userId/agentId/nextSeq。 */
    private void stubConversation(long nextSeq) {
        Document postImage = new Document("_id", new ObjectId(CONVERSATION_ID))
            .append("userId", USER_ID)
            .append("agentId", AGENT_ID)
            .append("nextSeq", nextSeq);
        when(conversations.findOneAndUpdate(any(Bson.class), any(Bson.class), any(FindOneAndUpdateOptions.class)))
            .thenReturn(postImage);
    }

    /** 消息的 AFTER 文档（findOneAndUpdate 带 ReturnDocument.AFTER 的返回）；传 null 就是"消息不存在"。 */
    private void stubMessageAfterImage(Document afterImage) {
        when(messages.findOneAndUpdate(any(Bson.class), any(Bson.class), any(FindOneAndUpdateOptions.class)))
            .thenReturn(afterImage);
    }

    /**
     * 会话行的<b>读</b>路径：{@code updateAndPublish} 不写会话行，userId 只能自己 find 一次取；
     * 传 null 就是"会话不存在"（真实驱动在匹配不到时 {@code first()} 返回 null，不是抛）。
     */
    private void stubConversationRead(Document conversation) {
        @SuppressWarnings("unchecked")
        FindIterable<Document> found = mock(FindIterable.class);
        when(found.first()).thenReturn(conversation);
        when(conversations.find(any(Bson.class))).thenReturn(found);
    }

    /** 渲染组合更新再取 $set.lastDigest：底层是 BsonString 还是 String 不当作契约，两种形状都认。 */
    private static String storedLastDigest(Bson update) {
        Object raw = ((Map<?, ?>) update.toBsonDocument().get("$set")).get("lastDigest");
        return raw instanceof BsonValue bsonValue ? bsonValue.asString().getValue() : String.valueOf(raw);
    }

    /** 记录型发布口：publish 不炸，把每次调用原样留下来；isOnline 本任务用不到。 */
    private static final class RecordingPublisher implements RealtimePublisher {

        private Long userId;
        private final List<RealtimeEvent> events = new ArrayList<>();

        @Override
        public void publish(long userId, RealtimeEvent event) {
            this.userId = userId;
            events.add(event);
        }

        @Override
        public boolean isOnline(long userId) {
            return false;
        }
    }
}
