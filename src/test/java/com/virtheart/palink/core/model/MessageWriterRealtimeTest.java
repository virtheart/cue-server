package com.virtheart.palink.core.model;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.virtheart.palink.core.realtime.RealtimeEvent;
import com.virtheart.palink.core.realtime.RealtimePublisher;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发布钩子的两条行为（spec §3.3：{@code append} 是唯一发布点）：
 * ① 正常路径——落库成功 ⇒ 恰一条 {@code message.created}，字段取自会话文档与那一份 digest；
 * ② 推送口抛异常——返回值、落库、调用方都不受任何影响。
 *
 * <p>替身口径：手动构造 {@code MessageWriter}（mongoClient=null）并以匿名子类覆写
 * {@code conversations()/messages()} 两个公开访问口——本仓没有可用的 Mongo 测试面，
 * 不为此新起第二套（真链路由 T4 门控真跑覆盖）；{@code resolveDatabaseName} 是
 * {@code @PostConstruct}，手造实例永不走它，也就永不碰 URI 与任何外部资源。
 */
class MessageWriterRealtimeTest {

    private static final String CONVERSATION_ID = "66f0c0ffee66f0c0ffee0011";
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
        RealtimePublisher exploding = new RealtimePublisher() {
            @Override
            public void publish(long userId, RealtimeEvent event) {
                throw new RuntimeException("推送口炸了");
            }

            @Override
            public boolean isOnline(long userId) {
                return false;
            }
        };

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
                assertThat(event.getFormattedMessage()).contains("新消息事件推送失败", "user=7");
                assertThat(event.getThrowableProxy()).isInstanceOf(ThrowableProxy.class);
            });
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

    /** 会话 post-image：findOneAndUpdate 的 AFTER 返回，本就带着 userId/agentId/nextSeq。 */
    private void stubConversation(long nextSeq) {
        Document postImage = new Document("_id", new ObjectId(CONVERSATION_ID))
            .append("userId", USER_ID)
            .append("agentId", AGENT_ID)
            .append("nextSeq", nextSeq);
        when(conversations.findOneAndUpdate(any(Bson.class), any(Bson.class), any(FindOneAndUpdateOptions.class)))
            .thenReturn(postImage);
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
