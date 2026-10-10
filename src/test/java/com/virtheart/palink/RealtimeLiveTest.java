package com.virtheart.palink;

import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.virtheart.palink.core.realtime.RealtimeEvent;
import com.virtheart.palink.core.realtime.RealtimePublisher;
import com.virtheart.palink.core.realtime.TokenResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 门控端到端：在真端口（{@code RANDOM_PORT}）上把实时链路整条走一遍——握手鉴权 + 事件送达（spec §3.1/§3.2）。
 *
 * <p><b>跑法</b>（手动执行；Redis 连本机 {@code .env} 那一套，MySQL 必须指到自建的一次性容器）：
 * <pre>
 * cd CueServer
 * set -a; . ./.env; set +a
 * docker run -d --name persona-t7-live -p 127.0.0.1:3399:3306 \
 *   -e MYSQL_ROOT_PASSWORD="$MYSQL_ROOT_PASSWORD" -e MYSQL_DATABASE=cue \
 *   -e MYSQL_USER="$MYSQL_USER" -e MYSQL_PASSWORD="$MYSQL_PASSWORD" mysql:8.0
 * until docker exec persona-t7-live mysql -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" -e "SELECT 1" &gt;/dev/null 2&gt;&amp;1; do sleep 2; done
 * mvn -q -Dtest=RealtimeLiveTest -Dpalink.realtime.live=true -Dpalink.test.user-id=&lt;id&gt; \
 *   -Dspring.datasource.url="jdbc:mysql://127.0.0.1:3399/cue?useSSL=false&amp;allowPublicKeyRetrieval=true" test
 * docker rm -f persona-t7-live
 * </pre>
 * <b>那条 {@code -Dspring.datasource.url} 覆盖是必须的，不是可选</b>（fix round 1 补的手册缺口）：本类是
 * {@code @SpringBootTest}，上下文一起来 Flyway 就跑迁移；照抄旧命令少了它，V3 就被打到
 * {@code 127.0.0.1:3306} 那个开发库上，而这件事在测试输出里一个字都看不见（只写在日志里）。
 * Mongo 侧本类不需要覆盖键——它一个业务行都不写（真库写探针在 {@code MessageWriterLiveTest}，
 * 那个类才带一次性库的 {@code spring.mongodb.uri} 覆盖）。
 *
 * <p>{@code -Dpalink.test.user-id=<id>} <b>必填</b>：本类会给该账号 {@code StpUtil.login} 铸一把真会话，
 * 而 {@code sa-token.is-concurrent=false} 会<b>顶掉该账号已有的会话</b>——所以<b>别用你正在登录的账号</b>
 * （填一个库里没有的号也行：整条链路只碰 Redis 与内存 Hub，不查这个号在不在）；
 * 跑完还会在 Redis 留一条 30 天期的 Sa-Token token（自会过期；这里不主动 logout——那又是"动一次线上会话"）。
 * 不带 {@code -Dpalink.realtime.live=true} 时整类跳过（{@link EnabledIfSystemProperty}）：
 * 裸 {@code mvn test} 里它是 SKIPPED，一行业务数据都不碰。
 *
 * <p><b>它证明什么</b>（替身单测证明不了的四件事）：
 * <ol>
 *   <li>没 {@code Authorization} 头的握手被<b>真容器</b>拒成 401——拦截器 → servlet 容器 → 真 WS 客户端异常，
 *       整条真路径；"连上了但收不到消息"是另一种形状，判据见下；</li>
 *   <li>{@code StpUtil.login} 在 Redis 铸出的真 token 能被<b>握手那条生产解析链</b>认回同一个 userId；</li>
 *   <li>带 token 连上后，{@link RealtimePublisher#publish} 的事件在 5 秒内落到真客户端，
 *       信封 {@code v/type/data} 里的 conversationId 与 seq 与发出的一字不差；</li>
 *   <li>连上后发 {@code {"v":1,"type":"ping"}} 能在真 WS 传输上换回 pong——handler 的 ping 判定
 *       （"负载里包含 "ping" 记号"，不是整串相等）此前没有测试，这条把信封形状的 ping 钉在真链路上。</li>
 * </ol>
 *
 * <p><b>为什么"连不上"要判在 future 的异常上</b>：{@code StandardWebSocketClient} 把
 * {@code connectToServer} 的失败包进 {@code CompletableFuture}（Spring 7 里 {@code execute} 返回
 * {@code CompletableFuture}，不再是 {@code ListenableFuture}），所以"被拒"= 那个 future 以异常完成；
 * 而"连上了"= 正常完成并给出 session。两者不会混：正常完成在这里直接红，
 * 超时（{@link TimeoutException}）也单独判红——服务端一个字都没答，不等于它拒了。
 * 光看"连不上"不够，还要把服务端那把 401 从异常链里认出来：connection refused 之类的"连不上"
 * 同样进不了这个分支，但它证明不了握手鉴权生效。
 *
 * <p><b>它不做什么</b>：<b>不写任何业务行</b>——事件由 {@code publisher.publish} 直发，
 * 不走 {@code MessageWriter.append}（"写完即发"由 {@code MessageWriterRealtimeTest} 单测钉住，
 * 真库里的 append 与 updateAndPublish 由 {@code MessageWriterLiveTest} 那条写探针跑，写入落一次性库）。
 * 唯一的写入是 Sa-Token 在 Redis 里的 token 记录——铸 token 就是为了它。
 * 用户 id 不猜：{@code -Dpalink.test.user-id} 缺了/非数字都当场红（原因见跑法——默认读"库里第一行"等于把
 * 他正在登录的那个账号列为头号候选来顶下线）。
 *
 * <p><b>为什么发事件前要等一拍 isOnline</b>：101 响应先于服务端的 {@code afterConnectionEstablished}
 * 里的 register 落定，连上就 publish 存在真实丢事件的窗口（Hub 里还没有这条 session）。
 * 等 {@link RealtimePublisher#isOnline} 为真再发，这一跑才是确定性的——顺带把 isOnline 这条面也在真端口上钉了。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    // 本类连的是 .env 那个库：三条 @Scheduled 都必须停摆（Ruling 33）。
    // 轮询器首轮单独推迟一天——只设间隔的话，上下文起来 5 秒后那一次仍会真的领走真实用户的任务；
    // 回收器更直接：一轮扫描会把真实用户正在跑的 Pod 删掉。
    "palink.sandbox.poll-initial-delay-ms=86400000",
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    // Task 10 的未决授权回收器（第三条 @Scheduled）：一轮授权清扫会把 .env 库里过期未决的授权翻成
    // EXPIRED，并给真实账号推一条 message.updated 出去
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.realtime.live", matches = "true")
class RealtimeLiveTest {

    /** 事件、pong 与握手都该在转瞬之间完成；5 秒是 brief 定的上限，三处（收事件、收 pong、等连接）共用它。 */
    private static final long TIMEOUT_SECONDS = 5L;

    /** 等 Hub 登记这条连接的宽限：真实现是毫秒级，给 2 秒只为把"调度慢半拍"与"根本没登记"分开。 */
    private static final Duration ONLINE_WAIT = Duration.ofSeconds(2);

    /** 发出的事件载荷：seq 取 42、conversationId 取一个只属于本类的假值——断言端要能认出"就是这一条"。 */
    private static final String CONVERSATION_ID = "66f0c0ffee66f0c0ffee9001";
    private static final long SEQ = 42L;
    private static final long AGENT_ID = 9_001L;

    @LocalServerPort
    private int port;

    @Autowired
    private RealtimePublisher publisher;

    @Autowired
    private TokenResolver tokenResolver;

    @Test
    void 没token连不上而带token连上后能收到事件与pong() throws Exception {
        long userId = resolveUserId();
        URI wsUri = URI.create("ws://127.0.0.1:" + port + "/ws");
        StandardWebSocketClient client = new StandardWebSocketClient();

        // ---- 1) 没 token：握手必须被拒（401），不是"连上了但收不到消息" ----
        CompletableFuture<WebSocketSession> rejected =
            client.execute(new CollectingHandler(), new WebSocketHttpHeaders(), wsUri);

        Throwable rejection = null;
        WebSocketSession unexpectedSession = null;
        try {
            unexpectedSession = rejected.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        catch (ExecutionException | TimeoutException ex) {
            rejection = ex;
        }
        finally {
            // 正常路径下这里是 null（future 已异常完成）；只有"回归成能连上"这条红路径才需要收尾
            if (unexpectedSession != null) {
                unexpectedSession.close(CloseStatus.NORMAL);
            }
        }

        assertThat(rejection)
            .as("没有 Authorization 头的客户端必须连不上：连上了就是裸奔")
            .isNotNull();
        assertThat(rejection)
            .as("超时不是拒绝：服务端一个字都没答，与验不过直接 401 是两回事")
            .isNotInstanceOf(TimeoutException.class);
        assertThat(causeChain(rejection))
            .as("拒绝必须是服务端那把 401 打回来的（connection refused 之类的「连不上」证明不了握手鉴权生效）")
            .contains("401");
        // 原样打出来：报告里"没 token 是怎么被拒的"就是这一行，不是断言文本
        System.out.println("RealtimeLiveTest 没token被拒=" + causeChain(rejection));

        // ---- 2) 铸一把真 token：走的就是生产登录那条路（Sa-Token 把 token 记进 Redis） ----
        // 形状与 UserServiceImpl.login 一字不差（login 后同请求内取 getTokenValue），
        // 只是测试线程里没有 HTTP 请求：Sa-Token 自带的 mock 上下文提供请求/响应/存储三件套
        // （setMockContext 在 finally 里清上下文），token 本身仍是真货——它落 Redis，
        // 下一步要被握手那条生产解析链认回来，认不回就红
        String token = SaTokenContextMockUtil.setMockContext(() -> {
            StpUtil.login(userId);
            return StpUtil.getTokenValue();
        });
        assertThat(token).as("StpUtil.login 没给出 token（Redis 里的会话没建起来？）").isNotBlank();
        assertThat(tokenResolver.userIdOf(token))
            .as("铸出的 token 必须能被握手那条生产解析链（SaTokenResolver → StpUtil.getLoginIdByToken）"
                + "认回同一个 userId，否则第 3 步连上的是别人")
            .isEqualTo(userId);

        // ---- 3) 带 token 连上：publish 一条，客户端在 5 秒内收到同名的 JSON ----
        CollectingHandler collector = new CollectingHandler();
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        // 头名与 REST 完全同口径：application.yaml 的 sa-token.token-name=Authorization，值原样、无 Bearer 前缀
        headers.set(HttpHeaders.AUTHORIZATION, token);

        WebSocketSession session =
            client.execute(collector, headers, wsUri).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try {
            awaitOnline(userId);

            publisher.publish(userId, RealtimeEvent.messageCreated(
                CONVERSATION_ID, SEQ, AGENT_ID, "AGENT", "TEXT", "端到端事件的摘要", System.currentTimeMillis()));

            String payload = collector.received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat(payload)
                .as("5 秒内没收到事件：握手通了，但 publish 没送到这条连接上")
                .isNotNull();
            // 原样打出来：报告里的"收到的那串 JSON"就是它，不是断言文本
            System.out.println("RealtimeLiveTest 收到事件=" + payload);

            JSONObject envelope = JSONUtil.parseObj(payload);
            assertThat(envelope.getInt("v")).as("信封版本位").isEqualTo(1);
            assertThat(envelope.getStr("type")).as("事件名：客户端按它分发，认不出就当未知事件忽略").isEqualTo("message.created");
            JSONObject data = envelope.getJSONObject("data");
            // 转成 Object 再断言：hutool 的 JSONObject 同时是 Map 与 Iterable，assertThat 会二义
            assertThat((Object) data).as("信封必须有 data 这一层（v/type/data 三键是写死的契约）").isNotNull();
            assertThat(data.getStr("conversationId"))
                .as("收到的 conversationId 必须与发出的一致——客户端拿它定位哪条会话有新消息")
                .isEqualTo(CONVERSATION_ID);
            assertThat(data.getLong("seq"))
                .as("收到的 seq 必须与发出的一致——客户端拿它当拉增量的游标，错一个号就是漏一条消息")
                .isEqualTo(SEQ);

            // ---- 4) ping→pong：发一个带信封的 ping，5 秒内必须换回 pong ----
            // 发 {"v":1,"type":"ping"} 而不是光秃秃的 "ping"：handler 的判定是"负载里包含 \"ping\" 记号"
            // （不是整串相等），信封形状才是客户端的真实发法——也正因此，把 handler 改成"只认整串相等"会被这条咬红
            session.sendMessage(new TextMessage("{\"v\":1,\"type\":\"ping\"}"));

            String pong = collector.received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThat(pong)
                .as("5 秒内没收到 pong：handler 的 ping→pong 在真 WS 传输上没走通（事件能到、pong 不到＝坏在 handler 那段）")
                .isNotNull();
            // 原样打出来：pong 的字面量由 RealtimeEventTest 钉住，这里钉的是"真端口上的真往返"
            System.out.println("RealtimeLiveTest 收到pong=" + pong);
            JSONObject pongEnvelope = JSONUtil.parseObj(pong);
            assertThat(pongEnvelope.getInt("v")).as("pong 信封版本位").isEqualTo(1);
            assertThat(pongEnvelope.getStr("type"))
                .as("客户端靠 pong 重置心跳计时；不是 pong 的回复会被当成异常")
                .isEqualTo("pong");
        }
        finally {
            session.close(CloseStatus.NORMAL);
        }
    }

    /**
     * 用户 id：{@code -Dpalink.test.user-id} <b>必填</b>，缺失/空白/非数字都当场红——不猜、不默认。
     *
     * <p>这个号会被铸一把真登录会话，而 {@code sa-token.is-concurrent=false} 会顶掉它已有的会话：
     * 之前默认读 {@code cue_user} 的第一行，等于把"正在登录的那个账号"列为头号候选来踢下线（Ruling 12）。
     * 填一个库里没有的号也完全可用：整条链路只碰 Redis 与内存 Hub，不查这个号在不在。
     */
    private long resolveUserId() {
        String raw = System.getProperty("palink.test.user-id");
        if (raw == null || raw.isBlank()) {
            throw new AssertionError("-Dpalink.test.user-id=<id> 必填：这条测试会给该账号铸一把登录会话，"
                + "is-concurrent=false 下会顶掉它已有的会话，别用你正在登录的账号");
        }
        try {
            return Long.parseLong(raw);
        }
        catch (NumberFormatException ex) {
            throw new AssertionError("-Dpalink.test.user-id=" + raw + " 不是数字：期望一个整数用户 id"
                + "（如 -Dpalink.test.user-id=1），别用你正在登录的账号", ex);
        }
    }

    /**
     * 等服务端把这条连接登记进 Hub（{@code isOnline} 是生产查询口，也是最准的就绪信号）。
     *
     * <p>101 先于服务端的 register 落定，连上就 publish 有丢事件的真实窗口；这里等它落定，
     * 让"没收到事件"只可能是真的坏，而不是把自己跑成了竞态。
     */
    private void awaitOnline(long userId) throws InterruptedException {
        long deadline = System.nanoTime() + ONLINE_WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (publisher.isOnline(userId)) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("连接已建立但 isOnline 仍为 false：Hub 没登记这条连接（user=" + userId
            + "），事件必然送不到");
    }

    /** 异常链上每一层的 toString 拼成一行——"拒了没有"靠服务端返回的那句话判，不靠异常类型。 */
    private static String causeChain(Throwable failure) {
        List<String> lines = new ArrayList<>();
        for (Throwable current = failure; current != null; current = current.getCause()) {
            lines.add(current.toString());
        }
        return String.join(" <- ", lines);
    }

    /** 收事件的客户端：把每条文本原样丢进队列，断言端以超时取——收不到就是 null，不是干等。 */
    private static final class CollectingHandler extends TextWebSocketHandler {

        private final BlockingQueue<String> received = new LinkedBlockingQueue<>();

        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) {
            received.add(message.getPayload());
        }
    }
}
