package com.virtheart.palink;

import com.virtheart.palink.core.model.MessageWriter;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.Date;

import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 门控真库探针：{@link MessageWriter#updateAndPublish} 在<b>真 Mongo</b>上改的就是那一条，
 * 而会话文档改前改后<b>整体相等</b>——取号 {@code nextSeq}、{@code lastDigest}、{@code lastMessageAt}、
 * {@code updateTime} 一个都没动（Task 7 fix round 1 从 {@code RealtimeLiveTest} 整条搬来，
 * 那个类恢复成它原本的"不写任何业务行"）。
 *
 * <p><b>为什么必须单独一个类</b>：一个类里的两条用例共用同一个缓存的 Spring 上下文，
 * 也就是共用同一个 {@code spring.mongodb.uri}，做不到"一条零写入、一条写、而且写的那条指到别的库"。
 * 把写探针搬出来，才谈得上下面那条一次性库；用 {@code @DirtiesContext} 之类的把两条塞回一个类，
 * 换来的是上下文反复重建，而且"这个类零写入"这条契约仍然是被改写的状态。
 *
 * <p><b>写入落在一次性库 {@value #THROWAWAY_DATABASE}，不落开发者的库</b>：类上那条
 * {@code spring.mongodb.uri} 覆盖（键名以 {@code application.yaml} 里实际用的那一个为准，
 * 不是 {@code spring.data.mongodb.uri}）只换路径段上的库名，主机/账号/凭据仍走 {@code .env}。
 * {@code MessageWriter.resolveDatabaseName} 是按 URI 的路径段取库名的，所以整库都是本次探针的产物：
 * 就算 JVM 在 insert 与 {@code @AfterEach} 之间被打断（崩溃、{@code kill -9}、Ctrl-C，
 * 或 Mongo 抖动让那两次 delete 自己抛），孤儿文档也留在一次性库里，{@code dropDatabase()} 一把收干净——
 * 而 {@code RealtimeLiveTest} 那个类从此不再有任何写入残留的可能。
 *
 * <p><b>动手之前先验库名</b>：用例第一句断言当前上下文真指着 {@value #THROWAWAY_DATABASE}。
 * 覆盖键哪天失效（改名、被删、被 {@code application.yaml} 的顺序压过去），这条会在<b>第一次写之前</b>红，
 * 而不是悄悄把探针写进 {@code cue}。
 *
 * <p><b>它证明什么</b>（{@code MessageWriterRealtimeTest} 那九条替身用例证明不了的）：那里只看得见
 * 生产代码交给集合的那份 Bson，看不见 Mongo 真的按它改了什么、有没有顺手碰坏会话行。
 *
 * <p><b>跑法</b>（手动执行；{@code .env} 只 source 进环境，命令里不含任何值）：
 * <pre>
 * cd CueServer
 * set -a; . ./.env; set +a
 * # 1) 自建一次性 MySQL：Flyway 在这个空库里现跑 V1→V2→V3，绝不碰 127.0.0.1:3306 那个开发库
 * docker run -d --name persona-t7-probe -p 127.0.0.1:3399:3306 \
 *   -e MYSQL_ROOT_PASSWORD="$MYSQL_ROOT_PASSWORD" -e MYSQL_DATABASE=cue \
 *   -e MYSQL_USER="$MYSQL_USER" -e MYSQL_PASSWORD="$MYSQL_PASSWORD" mysql:8.0
 * until docker exec persona-t7-probe mysql -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" -e "SELECT 1" &gt;/dev/null 2&gt;&amp;1; do sleep 2; done
 * # 2) 门控打开 + 数据源覆盖到 3399（Mongo 不用在命令行覆盖：类上那条已经指向一次性库）
 * mvn -q -Dtest=MessageWriterLiveTest -Dpalink.realtime.live=true \
 *   -Dspring.datasource.url="jdbc:mysql://127.0.0.1:3399/cue?useSSL=false&amp;allowPublicKeyRetrieval=true" test
 * # 3) 收尾：容器删掉，一次性 Mongo 库整个 drop（本类的写入只可能出现在这里）
 * docker rm -f persona-t7-probe
 * docker exec cue-mongo mongosh --quiet -u "$MONGO_USERNAME" -p "$MONGO_PASSWORD" \
 *   --authenticationDatabase "${MONGO_AUTH_SOURCE:-admin}" \
 *   --eval 'db.getSiblingDB("cue_probe_t7").dropDatabase()'
 * </pre>
 * <b>第二条命令里那条 {@code -Dspring.datasource.url} 是必须的，不是可选</b>：本类是
 * {@code @SpringBootTest}，上下文一起来 Flyway 就跑迁移；照抄命令少了它，V3 就被打到 3306 那个开发库上，
 * 而这件事在测试输出里看不见（只写在日志里）。不带 {@code -Dpalink.realtime.live=true} 时整类 SKIPPED
 * （{@link EnabledIfSystemProperty}）：裸 {@code mvn test} 里它连 Mongo 都不连。
 *
 * <p><b>种属只属于本用例的一行会话</b>：{@code _id} 现取随机 ObjectId（撞不上任何真实会话），
 * 归在一个不存在的用户名下（{@link #SEED_USER_ID}），名下只有一张卡。事件照样走完
 * {@code publishQuietly}（Hub 里没有这条连接就是 no-op），但不会把 {@code message.updated}
 * 推给他正在用的账号；真实用户的会话列表也看不见这两行——所有面向用户的查询都按 {@code userId} 过滤。
 * {@code @AfterEach} 按那个 id 删净，断言失败也照删。
 */
@SpringBootTest(properties = {
    // 一次性 Mongo 库：键名照 application.yaml 里那一份（spring.mongodb.uri），
    // 库名换成 cue_probe_t7——MessageWriter.resolveDatabaseName 按 URI 路径段取库名，整库都是探针的。
    // 主机/账号/认证库仍从 .env 那三个变量取，所以这里没有落第二份凭据。
    // 库名必须写成 MessageWriterLiveTest.THROWAWAY_DATABASE 这种<b>限定形式</b>：注解里裸用本类的静态常量
    // 是非法前向引用（javac: 找不到符号），而复制字面量就成了两处各指一个库——限定名让这两处只有一个真相，
    // 对不上就编译不过去，而不是等用例第一句的库名断言去红。
    "spring.mongodb.uri=mongodb://${MONGO_USERNAME}:${MONGO_PASSWORD}@${MONGO_HOST:127.0.0.1}:27017/"
        + MessageWriterLiveTest.THROWAWAY_DATABASE + "?authSource=${MONGO_AUTH_SOURCE:admin}",
    // 本类连的是真 .env 那套：三条 @Scheduled 都必须停摆（Ruling 33，与 RealtimeLiveTest 同口径）。
    // 轮询器首轮推迟一天——只设间隔的话，上下文起来 5 秒后那一次仍会真的领走真实用户的任务；
    // 回收器更直接：一轮扫描会把真实用户正在跑的 Pod 删掉。
    "palink.sandbox.poll-initial-delay-ms=86400000",
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    // Task 10 的未决授权回收器（第三条 @Scheduled）：一轮 sweep 会把 .env 库里过期未决的授权翻成 EXPIRED
    // 并改写那张卡片消息——本类断言的正是消息写入与推送，绝不该有人在断言之间动同一条集合
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.realtime.live", matches = "true")
class MessageWriterLiveTest {

    /**
     * 一次性库名：与类上那条覆盖里的路径段是同一个常量（编译期拼接，两处改不到一起就编译不过去）。
     * 用完 {@code db.getSiblingDB("cue_probe_t7").dropDatabase()} 收干净。
     *
     * <p>不带 {@code private} 不是笔误：类自己的注解里访问不到私有成员（javac 报"是 private 访问控制"），
     * 包内可见刚好让上面那条拼接与用例里的库名断言共用这一个值。
     */
    static final String THROWAWAY_DATABASE = "cue_probe_t7";

    /** 种的会话归在这个用户名下：一个不存在的号，残留既显示不到端上，也不会把事件推给他正在用的账号。 */
    private static final long SEED_USER_ID = 9_001_001L;

    private static final long AGENT_ID = 9_001L;

    @Autowired
    private MessageWriter messageWriter;

    /** 本用例种的会话 id；{@code @AfterEach} 只按它删，删不到就是给下一遍留残行。 */
    private ObjectId seededConversationId;

    /**
     * 真库里改一条消息：按 id 读回来的 content 是新那一份，而会话文档改前改后整体相等。
     *
     * <p>基线取在 {@code append} 之后、{@code updateAndPublish} 之前——append 会改会话行那五样
     * （{@code nextSeq}/{@code lastType}/{@code lastDigest}/{@code lastMessageAt}/{@code updateTime}），
     * 那部分是 append 的应有之义，本条要钉的是<b>改一条消息不许再碰它们</b>。
     */
    @Test
    void 真库里改一条消息只改那一条而会话行一个字段都没动() {
        // 写之前先认库名：覆盖失效时这条会在第一次写之前红，而不是把探针写进开发者的 cue 库
        assertThat(messageWriter.database().getName())
            .as("本类的写入必须落在一次性库：spring.mongodb.uri 那条覆盖失效了（改名/被删/被压住），"
                + "再往下写就是动开发者正在用的库")
            .isEqualTo(THROWAWAY_DATABASE);

        ObjectId conversationId = new ObjectId();
        seededConversationId = conversationId;
        // 会话行按生产形状种（append 会改这五样，所以基线取在 append 之后、updateAndPublish 之前）
        Date seededAt = new Date(1_700_000_000_000L);
        messageWriter.conversations().insertOne(new Document("_id", conversationId)
            .append("userId", SEED_USER_ID)
            .append("agentId", AGENT_ID)
            .append("nextSeq", 1L)
            .append("lastType", "TEXT")
            .append("lastDigest", "列表上原来那一句")
            .append("lastMessageAt", seededAt)
            .append("createTime", seededAt)
            .append("updateTime", seededAt));

        Document card = messageWriter.append(conversationId.toHexString(), "AGENT", AGENT_ID,
            "AUTHORIZATION", "{\"status\":\"PENDING\"}", "FINAL");
        String messageId = card.getObjectId("_id").toHexString();
        Document conversationBefore = readSeededConversation(conversationId);

        messageWriter.updateAndPublish(conversationId.toHexString(), messageId, "{\"status\":\"ALLOWED\"}");

        Document messageAfter = messageWriter.messages().find(eq("_id", card.getObjectId("_id"))).first();
        assertThat(messageAfter).as("按 id 读不回来，下面两句就都是空话").isNotNull();
        assertThat(messageAfter.getString("content"))
            .as("真库里那一条的 content 真的换成了新那份：卡从待确认变成已同意，端上重进这一页也得是这个值")
            .isEqualTo("{\"status\":\"ALLOWED\"}");
        assertThat(messageAfter.getLong("seq"))
            .as("改内容不重新取号：还是 append 当时给它的那个号")
            .isEqualTo(card.getLong("seq"));

        assertThat(readSeededConversation(conversationId))
            .as("会话文档改前改后整体相等：nextSeq 取号、lastDigest、lastMessageAt、updateTime 一个都不许动——"
                + "给会话插一条并不存在的消息，列表页就会多出一个看不见的号与一句空摘要")
            .isEqualTo(conversationBefore);

        // 证据行（报告里"写入落在哪"就是这一行，取在 @AfterEach 删之前）：
        // 那一刻一次性库里真的有那两行，而开发者那个库的两个集合仍然是空的
        System.out.println("MessageWriterLiveTest 库=" + messageWriter.database().getName()
            + " 会话行数=" + messageWriter.conversations().countDocuments()
            + " 消息行数=" + messageWriter.messages().countDocuments()
            + " 卡片content=" + messageAfter.getString("content"));
    }

    /** 种的会话行按 id 读回；读不到就当场红，别让后面的"整体相等"对着 null 比。 */
    private Document readSeededConversation(ObjectId conversationId) {
        Document conversation = messageWriter.conversations().find(eq("_id", conversationId)).first();
        assertThat(conversation).as("种的会话行读不回来（库名/集合名对不上？）").isNotNull();
        return conversation;
    }

    /**
     * 删净本用例种的两行：先删消息再删会话——留着名下有消息的会话行，等于给会话列表留一条点进去
     * 有内容的死会话。断言失败也照跑，所以放在 {@code @AfterEach} 而不是测试体的 finally 里。
     * 真被打断没删成也不影响别人的库：这两行在一次性库里，drop 那个库就一起没了（见类注释）。
     */
    @AfterEach
    void deleteSeededRows() {
        if (seededConversationId == null) {
            return;
        }
        messageWriter.messages().deleteMany(eq("conversationId", seededConversationId));
        messageWriter.conversations().deleteOne(eq("_id", seededConversationId));
        seededConversationId = null;
    }
}
