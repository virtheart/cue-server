package com.virtheart.palink;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.agent.AgentPermissions;
import com.virtheart.palink.core.agent.ConfirmReaper;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.agent.ConfirmStates;
import com.virtheart.palink.core.agent.PersonaTools;
import com.virtheart.palink.core.agent.SandboxCallContext;
import com.virtheart.palink.core.agent.TaskPoller;
import com.virtheart.palink.core.agent.TaskQueue;
import com.virtheart.palink.core.agent.TaskStates;
import com.virtheart.palink.core.agent.TaskTrigger;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.model.AgentReplyService;
import com.virtheart.palink.core.model.CallLogWriter;
import com.virtheart.palink.core.model.MessageWriter;
import com.virtheart.palink.core.model.ModelCatalog;
import com.virtheart.palink.core.model.ModelFactory;
import com.virtheart.palink.core.model.ScriptedModels;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.ModelConfig;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.mapper.AgentTaskMapper;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import com.virtheart.palink.service.ConversationService;
import com.virtheart.palink.testsupport.SqlForensics;
import com.virtheart.palink.entity.vo.MessageVO;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 门控端到端：真 MySQL + 真 Mongo + 真 AgentScope 状态表 + 真框架实例，把
 * "脚本模型提议 → 权限门挂起 → 账本一行 + 会话一张卡 → 用户表态 → 恢复那一轮真的写了库"整条跑一遍。
 *
 * <p><b>它证明什么</b>（单测证明不了的）：挂起态真的按 {@code (user_id, session_id)} 落进了
 * {@code agentscope_sessions} 并能在<b>另一个任务</b>里读回来（内存 store 序列化不出错，真表才看得出来）、
 * {@code ConfirmResult} 真配得上被挂起那次调用的 {@code toolCallId}、{@code PersonaTools} 在真库上
 * 真的写了 {@code cue_agent} 那一行、卡片消息与账本状态同步、以及 {@code expect_*} 复核在真库上
 * 拦得住一次<b>已经点过头</b>的提议。这些都是"框架 + 我们的状态机"拼起来对不对，与模型会不会调工具无关，
 * 所以模型用脚本假实现（{@link ScriptedModels}）：不打网络、不花钱。
 *
 * <p><b>必须真挂起再点头，不能先种账本再点头</b>（派发补充 §1）：Task 9 的
 * {@code AgentReplyService#requireAskingCallStillPending} 会把"账本里挂着、状态里却没有那条 ASKING 调用"
 * 的恢复当场拦成 {@code IllegalStateException}。直接往 {@code cue_pending_confirm} 插一行假账本再去
 * {@code decide} 的写法（本轮之前那份 brief 的形状）跑不过这道守卫，一行库也不会被改。
 * 于是这里的第一段永远是"让真框架跑一轮把它 park 住"，第二段才是表态。
 *
 * <p><b>CONFIRM 任务不手搓</b>（派发补充 §3）：{@code decide} 认领成功后会经
 * {@code TaskQueue#enqueueConfirm} 排出一条形状正确的恢复任务（排队键取自卡片消息自己的 seq），
 * 本类从 {@code cue_task} 把它读回来交给 runner，并顺手断言那个键等于卡片消息的 seq ——
 * {@code cue_pending_confirm.id} 是全库自增、消息 seq 是每会话自增，两者不可比，
 * 拿 id 当 seq 会把恢复任务排到"清状态槽的那个普通回合"之后，用户点的那次同意就送不回去。
 *
 * <p><b>跑法</b>（手动执行；{@code .env} 只 source 进环境，命令里不含任何值）：
 * <pre>
 * cd CueServer
 * set -a; . ./.env; set +a
 * # 1) 一次性 MySQL：Flyway 在这个空库里现跑 V1→V2→V3→V4，绝不碰 127.0.0.1:3306 那个开发库
 * docker run -d --name persona-t11-probe -p 127.0.0.1:3399:3306 \
 *   -e MYSQL_ROOT_PASSWORD="$MYSQL_ROOT_PASSWORD" -e MYSQL_DATABASE=cue \
 *   -e MYSQL_USER="$MYSQL_USER" -e MYSQL_PASSWORD="$MYSQL_PASSWORD" mysql:8.0
 * until docker exec persona-t11-probe mysql -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" -e "SELECT 1" &gt;/dev/null 2&gt;&amp;1; do sleep 2; done
 * # 2) 门控打开 + 数据源覆盖到 3399（Mongo 的库名不用命令行覆盖：类上那条已经指到一次性库）
 * mvn -q -Dtest=PersonaConfirmLiveTest -Dpalink.persona.live=true \
 *   -Dspring.datasource.url="jdbc:mysql://127.0.0.1:3399/cue?useSSL=false&amp;allowPublicKeyRetrieval=true" test
 * # 3) 收尾：容器删掉；一次性 Mongo 库整个 drop（本类的写入只可能出现在那里）
 * docker rm -f persona-t11-probe
 * docker exec cue-mongo mongosh --quiet -u "$MONGO_USERNAME" -p "$MONGO_PASSWORD" \
 *   --authenticationDatabase "${MONGO_AUTH_SOURCE:-admin}" \
 *   --eval 'db.getSiblingDB("cue_probe_t11").dropDatabase()'
 * </pre>
 * <b>第 2 步里那条 {@code -Dspring.datasource.url} 是必须的，不是可选</b>：本类是
 * {@code @SpringBootTest}，上下文一起来 Flyway 就跑迁移，照抄命令少了它就是把 V3/V4 打到 3306
 * 开发者正在用的库上。这件事过去只写在注释里、跑起来看不见，所以 {@link #seedAgentAndConversation()}
 * 在<b>第一次写之前</b>断言这条连接拨出去的确实是 {@value #THROWAWAY_MYSQL_ADDRESS} 那台一次性实例
 * （判别子是连接的 {@code DatabaseMetaData#getURL()}，<b>不是</b> {@code SELECT @@port}：后者报的是容器内
 * mysqld 自己听的 3306，两台一模一样，实测写在 {@link #seedAgentAndConversation()} 的注释里）：
 * 数据源覆盖失效 ⇒ 红在写之前，而不是把合成数据、连带 {@code ConfirmReaper#sweep} 那条<b>全表</b>扫描
 * 落到开发者正在用的库上（sweep 会把每一条到点 PENDING 翻成 EXPIRED 并改写对应的卡片）。
 * 不带 {@code -Dpalink.persona.live=true} 时整类 SKIPPED（{@link EnabledIfSystemProperty}）：
 * 裸 {@code mvn test} 里它连库都不连。
 *
 * <p><b>它碰什么</b>：只用真 mapper 现插的合成档案（{@link #SEED_USER_ID}）与一次性库里现开的会话，
 * <b>不要求任何既有 agent、不改开发者手上任何一行数据</b>（派发补充 §2）。
 * MySQL 侧走一次性容器，Mongo 侧走类上那条 {@code spring.mongodb.uri} 覆盖到
 * {@value #THROWAWAY_DATABASE}：就算 JVM 死在写入与清理之间，残行也落在开发者的库之外。
 * {@code @AfterEach} 仍按记下的 id 精确物理删（{@code cue_pending_confirm} 与 {@code cue_agent} 都带
 * {@code @TableLogic}，走 mapper 只留下 {@code deleted=1} 的残行并把 {@code uk_tool_call} 永久占住，
 * 所以两张表都走裸 JDBC），外加按 {@code userId:会话 id} 删掉本会话在 {@code agentscope_sessions}
 * 里的那一格。第一次写之前先<b>两个落点都断言</b>：Mongo 的当前库名等于
 * {@value #THROWAWAY_DATABASE}，MySQL 的 连接的目的地是 {@value #THROWAY_MYSQL_PLACEHOLDER}；
 * 任一覆盖哪天失效，这条会在第一次写之前红。
 *
 * <p><b>三条 @Scheduled 全部停摆</b>（与 {@code MessageWriterLiveTest} 同口径，Ruling 33）：
 * 本类连的是 {@code .env} 那套 Mongo 与一个真数据源，轮询器一轮就会领走真实用户的任务，
 * 沙盒回收器一轮会删真实用户的 Pod，未决授权回收器一轮会把库里过期仍 PENDING 的授权翻成 EXPIRED
 * 并改写那张卡片——而本类的断言正好要看"没人表过态的卡仍是 PENDING"。
 *
 * <p><b>第二部分（本类现在的全部内容）</b>：派发补充 §4 的六笔真库账 + §4 第 6 条的多卡测量 + brief 第 4 条
 * 会话冻结核验，逐条都有自己的用例与显式断言，没有一条是"顺带覆盖"：
 * 越权 UPDATE 零行（外加同一工具同一张表的正控制）、{@code openCard} 回填前那行空串 {@code message_id}
 * 真的插进过真表（并把 Task 8 对它的处置钉上）、{@code decide} 的 {@code selectOne} 真带 {@code user_id}、
 * {@code uk_tool_call} 真挡住第二次同 id、{@code decide} 的 {@code @Transactional} 真回滚（用 part A §6
 * 那条无 mock 的口子：会话文档抽掉让 {@code updateAndPublish} 在真库上抛）、
 * {@code selectByToolCallId} 两个 {@code @Param} 落列并把跨租户撞号跑到 {@code FAILED}（走<b>真轮询器</b>）、
 * {@code selectExpiredPending} 只收到点的行、{@code expireStale} 的谓词里真没有 TTL、
 * {@code DATETIME(3)} 与 Java 时钟存取一致、回收器那行汇总在真行上数得对。
 * 多卡那一条<b>只测量不断言语义</b>（断言只留三处事实锚点），观察到的顺序如实打在证据行里。
 *
 * <p>这几件事里有三件（WHERE 里到底有没有那一列、两个 {@code @Param} 各落到哪一列、整会话那条查询
 * 带没带 TTL 条件）在 Java 层没有任何观测面——MyBatis-Plus 把列名与参数推迟到渲染 SQL 时才取，
 * 删掉条件整套单测照样绿。取证有两条线，分工写死在这里：
 * <ul>
 *   <li><b>承重的 SQL 谓词钉走 MyBatis 自己的插件缝</b>（{@link SqlForensics.StatementRecorder}：
 *       {@code StatementHandler#prepare} 上记下渲染后的语句与按位的参数值）。
 *       "这条 SELECT 里到底有没有 {@code user_id}"这件事由它钉，删掉谓词必须红，
 *       而且<b>不依赖 DEBUG 日志格式</b>。</li>
 *   <li><b>日志接管只用来钉日志里才有的东西</b>：{@code <== Updates: n} 那种回数、
 *       回收器/轮询器那几句业务 INFO/WARN。这几处天然依赖日志格式，所以它们旁边都站着行为断言，
 *       不单独承重。</li>
 * </ul>
 * 两条线的口子都在 {@link SqlForensics} 里（Task 11 fix round 1 抽成的 test-support 类），
 * 下一个门控类直接复用，不必再抄一遍。
 */
@SpringBootTest(properties = {
    // 一次性 Mongo 库：键名照 application.yaml 里那一份（spring.mongodb.uri），库名换成
    // cue_probe_t11——MessageWriter.resolveDatabaseName 按 URI 路径段取库名，整库都是本类的。
    // 主机/账号/认证库仍从 .env 那三个变量取，这里不落第二份凭据。
    // 常量必须写成 PersonaConfirmLiveTest.THROWAWAY_DATABASE 这种限定形式：注解里裸用本类的静态常量
    // 是非法前向引用（javac: 找不到符号），复制字面量就成了两处各指一个库。
    "spring.mongodb.uri=mongodb://${MONGO_USERNAME}:${MONGO_PASSWORD}@${MONGO_HOST:127.0.0.1}:27017/"
        + PersonaConfirmLiveTest.THROWAWAY_DATABASE + "?authSource=${MONGO_AUTH_SOURCE:admin}",
    // 轮询器首轮推迟一天：只设间隔的话，上下文起来 5 秒后那一次仍会真的领走真实用户的任务。
    "palink.sandbox.poll-initial-delay-ms=86400000",
    "palink.sandbox.poll-interval-ms=3600000",
    // 回收器更直接：一轮扫描会把真实用户正在跑的 Pod 删掉。
    "palink.sandbox.reaper-interval-ms=3600000",
    // Task 10 的未决授权回收器（第三条 @Scheduled）：一轮 sweep 会把过期未决的授权翻成 EXPIRED 并改卡片。
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.persona.live", matches = "true")
// 承重的 SQL 谓词钉要靠 MyBatis 插件缝里的语句与参数；这个配置只在本类的上下文里装那个记录器，
// 不改任何生产配置（生产侧的 mybatis-plus 段一个字没动）。
@Import(SqlForensics.RecordingConfiguration.class)
class PersonaConfirmLiveTest {

    /** 一次性 Mongo 库名：与类上那条覆盖里的路径段是同一个常量，用完 {@code dropDatabase()} 收干净。 */
    static final String THROWAWAY_DATABASE = "cue_probe_t11";

    /**
     * 一次性 MySQL 实例的<b>客户端拨出去的那个地址</b>（跑法第 1 步那个 {@code -p 127.0.0.1:3399:3306}
     * 的宿主机一侧）：落点断言与手册共用它。它不是"随便挑的端口"——本类的写入与回收器的<b>全表</b>扫描
     * 必须落在这个实例上，而 {@code 127.0.0.1:3306} 是开发者正在用的那个。
     *
     * <p>取"客户端这一侧的地址"而不是 {@code SELECT @@port}，理由写在
     * {@link #seedAgentAndConversation()} 里那条断言的注释上（实测那个写法分不出两台库）。
     */
    static final String THROWAWAY_MYSQL_ADDRESS = "127.0.0.1:3399";

    /** 种下去的档案与会话都归在这个合成用户名下：一个不存在的号，残行既显示不到端上，也推不到任何人。 */
    private static final long SEED_USER_ID = 9_011_001L;

    /**
     * 第二个人：六笔账里"别人的档案""别人的卡""跨租户撞号"都要一个真实的另一个归属人，
     * 而且他同样是一次性库里的合成号——本类从不读开发者库里的任何一行。
     */
    private static final long OTHER_USER_ID = 9_011_002L;

    /** 种的档案初始年纪；三条用例都从这里出发（脚本模型抄进 {@code expect_age} 的就是这个值）。 */
    private static final int SEED_AGE = 30;

    @Autowired
    private AgentReplyService runner;

    @Autowired
    private ConfirmService confirmService;

    @Autowired
    private TaskQueue taskQueue;

    @Autowired
    private AgentMapper agentMapper;

    @Autowired
    private AgentTaskMapper taskMapper;

    @Autowired
    private PendingConfirmMapper pendingMapper;

    @Autowired
    private MessageWriter messageWriter;

    @Autowired
    private DataSource dataSource;

    /** Task 10 的回收器：那笔"汇总 INFO 在真库上数得对"的账只能叫它自己扫真行。 */
    @Autowired
    private ConfirmReaper confirmReaper;

    /** 真轮询器：撞号那一笔要的不是"我 catch 到一个异常"，而是"用户这一次点下去在队列里留下什么"。 */
    @Autowired
    private TaskPoller taskPoller;

    /** USER 回合唯一的入队点（{@code expireStale} → {@code enqueue} 那个钩子本体），冻结核验走它。 */
    @Autowired
    private ConversationService conversationService;

    /**
     * MyBatis 插件缝里的语句记录器（由本类 {@code @Import} 的那个 test-support 配置提供）：
     * 承重的 SQL 谓词钉读它，不读 DEBUG 日志——{@code decide} 那条 {@code SELECT} 里
     * {@code user_id} 在不在，要能在日志格式改了之后仍然红。
     */
    @Autowired
    private SqlForensics.StatementRecorder recorder;

    /**
     * 型号装配口换成替身：一次性库里 {@code cue_model_config} 是空的（Flyway 只建结构），
     * 真 {@code ModelCatalog} 会回空候选、{@code ModelRouter} 当场报"没有可调度型号"，
     * 而本类要钉的是授权状态机不是型号调度。{@code candidates}/{@code occupy} 按
     * {@code AgentReplyResumeTest} 的同款桩法给，一个字节都不出网。
     */
    @MockitoBean
    private ModelCatalog modelCatalog;

    /** 真 {@code ModelFactory} 会拿替身给的 api_style 去 {@code ModelRegistry} 建真 HTTP 客户端（那就是打网络）。 */
    @MockitoBean
    private ModelFactory modelFactory;

    /** 调用日志不是本类的被测件：不留残行，也免掉为它额外清一张表。 */
    @MockitoBean
    private CallLogWriter callLogWriter;

    /**
     * 本类 INSERT 的 cue_agent 行 id；{@code @AfterEach} 只按它删。
     */
    private final List<Long> seededAgentIds = new ArrayList<>();

    /** 本类 INSERT 的 cue_pending_confirm 行 id（{@code openCard} 回填的自增 id）。 */
    private final List<Long> pendingIds = new ArrayList<>();

    /** 本类 INSERT 的 cue_task 行 id：普通回合那条 + {@code decide} 排出来的恢复那条。 */
    private final List<Long> taskIds = new ArrayList<>();

    /** 本类开出的会话（消息按会话 id 删，会话文档按 {@code _id} 删）。 */
    private final List<ObjectId> seededConversations = new ArrayList<>();

    /** 这些会话在 {@code agentscope_sessions} 里留下的 session 键（{@code userId + ":" + 会话 id}）。 */
    private final List<String> seededSessionKeys = new ArrayList<>();

    /** 主用例那一套场景：本人的档案、本人的会话、那条触发用的用户消息。 */
    private Scene scene;

    /**
     * 取证口子的本体（日志接管、裸 JDBC 读、语句文本的取法）：Task 11 fix round 1 把这些从本类抽进了
     * {@link SqlForensics}，为的是下一个门控类不必抄第二遍、抄出来的两份不会漂移。
     * 数据源是注入进来的，所以这个对象在 {@code @BeforeEach} 第一句才建。
     */
    private SqlForensics forensics;

    /**
     * 一套种好的场景：谁的档案、哪条会话、会话里那条触发普通回合的用户消息及其 seq。
     *
     * <p>做成一条记录而不是三个字段，是因为第二部分的六笔账大半要"再一套属于别人的场景"
     * （别人的会话、别人的卡、别人的 agentId）；那时候只要多调一次 {@link #seedScene(long, Integer)}，
     * 不必把已经写好的 {@link #park(Scene, String, Map)} 拆开重装。
     *
     * @param userId         归属人
     * @param agentId        种的档案 id
     * @param conversationId 现开的会话 id（hex）
     * @param triggerSeq     那条用户消息在会话里的 seq（普通回合任务的排队键）
     * @param age            档案此刻的年纪，也是 {@code expect_age} 该抄的那个值
     *                       （非 null：脚本模型把它直接抄进 {@code Map.of}，而 {@code Map.of} 不收 null）
     */
    private record Scene(long userId, long agentId, String conversationId, long triggerSeq, Integer age) {

        /** {@code MysqlAgentStateStore} 的主键形状：{@code userId + ":" + sessionId}。 */
        String sessionKey() {
            return userId + ":" + conversationId;
        }
    }

    @BeforeEach
    void seedAgentAndConversation() throws SQLException {
        forensics = new SqlForensics(dataSource);
        // 第一次写之前先认 Mongo 的落点：覆盖失效时这条会在写之前红，而不是把探针写进开发者的 cue 库
        assertThat(messageWriter.database().getName())
            .as("本类的写入必须落在一次性库：spring.mongodb.uri 那条覆盖失效了（改名/被删/被压住），"
                + "再往下写就是动开发者正在用的库")
            .isEqualTo(THROWAWAY_DATABASE);
        // 同一件事在 MySQL 那一侧原来只有类注释挡着（"照抄命令少了那条覆盖就是把 V3/V4 打到 3306"），
        // 一句断言都没有。Part B 之后这个洞的代价变了：本类直调 ConfirmReaper#sweep，
        // 而它是全表扫描（不带 user 过滤），会把扫到的每一条到点 PENDING 翻成 EXPIRED 并改写对应的卡片消息——
        // 误配到 127.0.0.1:3306 就是把他真用户的在线卡片静默置灰，而且测试输出里看不见。
        //
        // 判别子取"连接元数据里的 URL 就是我们拨出去的那个地址"，<b>不是</b> fix round 1 brief 首选的
        // {@code SELECT @@port}：那个变量报的是 mysqld <b>自己听的端口</b>，而一次性容器里它听的还是 3306
        // （{@code -p 127.0.0.1:3399:3306} 那个映射只有客户端看得见）。实测证据见本轮报告：
        // 在 3399 那个一次性实例上 {@code SELECT @@port} 回的是 "3306"，与开发者那台报的值一模一样——
        // 用它当判别子，正确的跑法每一次都红，而真正误配到 3306 的那一次反而和绿。
        // {@code DatabaseMetaData#getURL()} 是连接自己报的目的地，两台分得开。
        try (Connection landing = dataSource.getConnection()) {
            assertThat(landing.getMetaData().getURL())
                .as("本类的写入与回收器全表扫描必须落在一次性实例（" + THROWAWAY_MYSQL_ADDRESS
                    + "）上：数据源那条 -Dspring.datasource.url 覆盖失效了（少带、被压住、或指向别处），"
                    + "再往下写就是动 127.0.0.1:3306 那个开发中的库")
                .contains(THROWAWAY_MYSQL_ADDRESS);
        }
        // 型号装配的两个替身（理由见字段注释）：给 ModelRouter 一个能占的并发位与一行假配置
        ModelConfig row = new ModelConfig();
        row.setId(1L);
        row.setModelCode("scripted-model");
        row.setProvider("SCRIPTED");
        row.setApiStyle("OPENAI_COMPAT");
        row.setMaxConcurrency(1);
        when(modelCatalog.candidates()).thenReturn(List.of(new ModelCatalog.Callable(row, "test-key")));
        when(modelCatalog.occupy(any())).thenReturn(new ModelCatalog.Slot(new Semaphore(1), 1));
        scene = seedScene(SEED_USER_ID, SEED_AGE);
    }

    /**
     * 种一套场景：一行合成档案 + 一条现开的会话 + 会话里那条用户消息。
     *
     * @param userId 归属人；要"别人的场景"（越权、别人的卡那几笔账）就传另一个 userId
     * @param age    档案初始年纪
     * @return 这套场景，交给 {@link #park(Scene, String, Map)}
     */
    private Scene seedScene(long userId, Integer age) {
        long seeded = seedAgent(userId, age);
        ObjectId id = new ObjectId();
        seededConversations.add(id);
        seededSessionKeys.add(userId + ":" + id.toHexString());
        Date seededAt = new Date();
        // 会话行按生产形状种（append 会改那五样，lastDigest 之类先给一个看得境的原值）
        messageWriter.conversations().insertOne(new Document("_id", id)
            .append("userId", userId)
            .append("agentId", seeded)
            .append("nextSeq", 1L)
            .append("lastType", "TEXT")
            .append("lastDigest", "列表上原来那一句")
            .append("lastMessageAt", seededAt)
            .append("createTime", seededAt)
            .append("updateTime", seededAt));
        // 普通回合的历史就是从真 Mongo 读回来的这一条，不在这里抄一份假历史
        long triggerSeq = messageWriter.append(id.toHexString(), "USER", userId, "TEXT",
            "把你改成 33 岁", "FINAL").getLong("seq");
        return new Scene(userId, seeded, id.toHexString(), triggerSeq, age);
    }

    /**
     * 种一行合成档案：走<b>真 mapper</b>，这样 {@code @TableLogic}、自增 id 回填与四列的默认值
     * 都是真的，而不是测试里抄的一份行形状。
     *
     * @param userId 归属人；要"别人的档案"就用另一个 userId 再种一行
     * @param age    初始年纪，同时是脚本模型该抄进 {@code expect_age} 的那份旧值
     * @return 数据库回填的档案 id
     */
    private long seedAgent(long userId, Integer age) {
        Agent agent = new Agent();
        agent.setUserId(userId);
        agent.setName("t11-脊柱");
        // avatar 是 NOT NULL 且没有默认值：留 null 的话 MyBatis-Plus 把这一列整个从 INSERT 里省掉，
        // 真库上就是 ERROR 1364（与 cue_pending_confirm.message_id 同一个形状，见 PersonaSchemaConstraintTest）
        agent.setAvatar("");
        agent.setSystemPrompt("你是个会自己动手改设定的智能体。");
        agent.setGender("FEMALE");
        agent.setAge(age);
        agent.setLikes("手冲咖啡");
        assertThat(agentMapper.insert(agent)).as("档案行没插进去，后面三条用例都是在空上面比").isEqualTo(1);
        seededAgentIds.add(agent.getId());
        return agent.getId();
    }

    /**
     * 让<b>真框架</b>跑一个普通回合，把一次 {@code agent_update_persona} 提议停在 ASKING 上。
     *
     * <p>这一段就是 Task 6 的产物在真库上被验一次：权限门 park 住、框架把挂起态写进
     * {@code agentscope_sessions}、{@code handleAsking} 落账本行 + 会话里一张卡并回填 {@code message_id}。
     * 任务行也走真 {@code TaskQueue#enqueue}（普通回合唯一的入队口径），不是手搓的一条内存对象。
     *
     * @param target     在哪套场景上跑（谁的会话、哪个档案）
     * @param toolCallId 脚本模型这次发出的调用 id；真库上它是 {@code uk_tool_call} 那一列，每次都要新取
     * @param args       提议的参数，含模型抄的 {@code expect_*}
     * @return 账本里那一行（真 SQL 读回来的：状态 PENDING、{@code message_id} 已回填）
     * @throws SQLException 读 {@code cue_agent}/{@code agentscope_sessions} 失败——那是环境问题不是行为不对
     */
    private PendingConfirm park(Scene target, String toolCallId, Map<String, Object> args) throws SQLException {
        when(modelFactory.create(any())).thenReturn(new ScriptedModels(round -> proposal(toolCallId, args)));
        AgentTask turn = taskQueue.enqueue(target.agentId(), target.userId(), target.conversationId(),
            target.triggerSeq());
        taskIds.add(turn.getId());
        assertThat(turn.getStatus()).isEqualTo(TaskStates.QUEUED);

        runner.run(turn);

        PendingConfirm row = pendingMapper.selectByToolCallId(toolCallId, target.userId());
        assertThat(row).as("挂起的那一轮没在真库留下账本行").isNotNull();
        pendingIds.add(row.getId());
        assertThat(row.getStatus()).as("还没人表态").isEqualTo(ConfirmStates.PENDING);
        assertThat(row.getAgentId()).isEqualTo(target.agentId());
        assertThat(row.getProposed()).contains(toolCallId).contains(AgentPermissions.PERSONA_TOOL);
        // T6 那笔账在这条流程里自然覆盖：openCard 先插一行 message_id 为空串的账本再回填，
        // 那个空串形状在真表上插得进去（读回来的是回填后的值；空串那一档由 PersonaSchemaConstraintTest 钉）
        assertThat(row.getMessageId()).as("卡片消息 id 没回填回账本").isNotBlank();
        assertThat(personaColumns(target.agentId()).get("age"))
            .as("挂起的一轮不许把工具跑成写入").isEqualTo(String.valueOf(target.age()));
        // 框架真的把挂起态写进了那张真表：恢复回合读的就是这一格，这里不验就等守卫去撞。
        // 认的是小写 asking 而不是枚举名 ASKING——这是真表里读出来的事实：state_data 把那一条
        // tool_use 块存成 "state":"asking"（框架按枚举的小写名序列化），而 ToolCallState.ASKING
        // 是 Java 侧的名字。断言若照抄 Java 名，验的就不是那张表里到底存成了什么。
        assertThat(persistedState(target.sessionKey()))
            .as("挂起态没落进 agentscope_sessions：Task 9 的守卫在真库上不可能放行")
            .contains(toolCallId).containsIgnoringCase("asking");
        return row;
    }

    /**
     * 把 {@code decide} 认领成功后排出来的那条恢复任务读回来（派发补充 §3：不手搓任务行）。
     *
     * @param userId    归属人
     * @param pendingId 账本 id，即 {@code cue_task.pending_confirm_id}
     * @param cardSeq   卡片消息自己的 seq——恢复任务的排队键必须是它
     * @return 真库里的 CONFIRM 任务行
     */
    private AgentTask confirmTask(Long userId, Long pendingId, long cardSeq) {
        AgentTask task = taskMapper.selectOne(Wrappers.<AgentTask>lambdaQuery()
            .eq(AgentTask::getPendingConfirmId, pendingId)
            .eq(AgentTask::getUserId, userId));
        assertThat(task).as("decide 认领成功了却没排出恢复任务").isNotNull();
        taskIds.add(task.getId());
        assertThat(task.getTriggerType()).isEqualTo(TaskTrigger.CONFIRM);
        assertThat(task.getStatus()).as("入队而不是就地执行：领走它的是 TaskPoller").isEqualTo(TaskStates.QUEUED);
        assertThat(task.getSeq())
            .as("排队键必须是卡片消息自己的 seq，不是 cue_pending_confirm.id"
                + "（全库自增与每会话自增不可比）")
            .isEqualTo(cardSeq);
        return task;
    }

    /**
     * @param callId 这次调用的 id
     * @param args   提议的参数
     * @return 一次 {@code agent_update_persona} 提议的回复；权限表会把它 park 住，工具方法体一次都不进
     */
    private static ChatResponse proposal(String callId, Map<String, Object> args) {
        return ChatResponse.builder().id("r-" + callId)
            .content(List.of(toolUseBlock(callId, args))).finishReason("tool_calls").build();
    }

    /**
     * 一次 {@code agent_update_persona} 提议的那一块本身（{@link #proposal} 与多卡那一条共用它——
     * 一份 builder 形状写在两处就是等它漂移）。
     *
     * @param callId 这次调用的 id
     * @param args   提议的参数
     * @return 带 id、工具名、input 与 content 文本的 {@code ToolUseBlock}
     */
    private static ToolUseBlock toolUseBlock(String callId, Map<String, Object> args) {
        // content 是入参的 JSON 文本：框架执行工具前校验的是它，不是 input（ToolExecutor.java:204）
        return ToolUseBlock.builder().id(callId).name(AgentPermissions.PERSONA_TOOL)
            .input(args).content(JSONUtil.toJsonStr(args)).build();
    }

    /**
     * 恢复轮只需要一句定稿正文：工具是否真执行由 {@code cue_agent} 那一行回答，不由模型回答。
     *
     * @param text 本轮的定稿正文
     * @return 一句正文（脚本模型不再提任何工具）
     */
    private static ChatResponse text(String text) {
        return ChatResponse.builder().id("r-text")
            .content(List.of(TextBlock.builder().text(text).build()))
            .finishReason("stop").build();
    }

    /**
     * 裸 JDBC 读那一行的四个自我设定列——不经过实体映射与 {@code @TableLogic}，
     * 读到的是 MySQL 里此刻的字节。
     *
     * @param seededAgentId 档案 id
     * @return 四列的值（{@code null} 折成字面 "NULL"，让"没改"与"改成空"在断言里分得开）
     * @throws SQLException 读不到（连接或表形状问题）——那是环境问题，不是行为不对，报告里按环境说
     */
    private Map<String, Object> personaColumns(long seededAgentId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                 "SELECT gender, age, persona, likes, deleted FROM cue_agent WHERE id = ?")) {
            ps.setLong(1, seededAgentId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("cue_agent 里那一行不见了：清理跑在断言前面了？").isTrue();
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("gender", rs.getString("gender"));
                values.put("age", rs.getObject("age") == null ? "NULL" : String.valueOf(rs.getObject("age")));
                values.put("persona", rs.getString("persona") == null ? "NULL" : rs.getString("persona"));
                values.put("likes", rs.getString("likes"));
                values.put("deleted", String.valueOf(rs.getInt("deleted")));
                return values;
            }
        }
    }

    /**
     * @param pendingId 账本 id
     * @return 账本那一行的 status（裸 JDBC 读，绕开实体缓存）
     * @throws SQLException 读不到那一行
     */
    private String ledgerStatus(long pendingId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                 "SELECT status FROM cue_pending_confirm WHERE id = ?")) {
            ps.setLong(1, pendingId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("账本行不见了").isTrue();
                return rs.getString("status");
            }
        }
    }

    /**
     * @param sessionKey {@code MysqlAgentStateStore} 的 session 主键（{@code userId + ":" + 会话 id}）
     * @return 这一格里存的状态 JSON 全文（多行按 item_index 拼接）——挂起态在不在，读的就是这一段
     * @throws SQLException 状态表读不到
     */
    private String persistedState(String sessionKey) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                 "SELECT state_data FROM agentscope_sessions WHERE session_id = ? ORDER BY item_index")) {
            ps.setString(1, sessionKey);
            try (ResultSet rs = ps.executeQuery()) {
                StringBuilder all = new StringBuilder();
                while (rs.next()) {
                    all.append(rs.getString(1));
                }
                return all.toString();
            }
        }
    }

    /**
     * @param target 哪套场景
     * @param type   消息类型（TEXT / AUTHORIZATION）
     * @return 这条会话里最后一个该类型消息的文档；没有则返回 null
     */
    private Document lastMessageOfType(Scene target, String type) {
        return messageWriter.messages()
            .find(new Document("conversationId", new ObjectId(target.conversationId())).append("type", type))
            .sort(new Document("seq", -1)).limit(1).first();
    }

    /**
     * @param messageId 账本里记的那条卡片消息 id
     * @return 真 Mongo 里那条卡片消息（含恢复任务排队用的 seq）
     */
    private Document cardDocument(String messageId) {
        Document card = messageWriter.messages().find(eq("_id", new ObjectId(messageId))).first();
        assertThat(card).as("账本说它指向这条消息，会话里却没有").isNotNull();
        return card;
    }

    // ============================================== 第二部分：六笔真库账 + 一次多卡测量要用的口子
    // 上面那些是 part A 已有的件（Scene / seedScene / seedAgent / park / confirmTask /
    // personaColumns / ledgerStatus / persistedState / lastMessageOfType / cardDocument）。
    // 通用侦查件（日志接管、裸 JDBC 读、语句文本与谓词段的取法、插件缝里的语句与参数）已经抽进
    // SqlForensics（fix round 1 第 5 条），下面剩下的是<b>只属于这张账本</b>的形状：
    // 直插的账本行、按 id 的到期时刻摆法、真轮询器的收尾、恢复任务条数。

    /**
     * @param pendingIds 账本 id（本类自己种的，来自数据库自增，不是外部输入）
     * @return 这些账本行排出的恢复任务条数（"作废不入队"与"回滚没留下任务"两条都读这个）
     * @throws SQLException 读不到
     */
    private int resumeTaskCount(long... pendingIds) throws SQLException {
        if (pendingIds.length == 0) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM cue_task WHERE pending_confirm_id IN (");
        for (int i = 0; i < pendingIds.length; i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(')');
        Object[] args = new Object[pendingIds.length];
        for (int i = 0; i < pendingIds.length; i++) {
            args[i] = pendingIds[i];
        }
        return forensics.count(sql.toString(), args);
    }

    /**
     * 直插一行账本（真 mapper、真表、真列默认值）：到期那几笔账要按分钟级摆 {@code expires_at}，
     * 走 {@code openCard} 就只能拿到 {@code now+30min} 那一个值，量不出"只收到点的行"。
     *
     * <p>种的形状照生产：状态给 {@link ConfirmStates} 里的字面量，{@code message_id} 由调用方决定
     * 是空串（残留行）、真卡片 id、还是一个合法却不存在的 id（"读不回卡片文档"那一档）。
     *
     * @param target     挂在哪套场景上（决定 conversation_id / agent_id / user_id 三列）
     * @param toolCallId 这一行的唯一键值（每次现取，撞了就是本类自己的 bug）
     * @param messageId  卡片消息 id，见上
     * @param status     状态
     * @param expiresAt  到期时刻（要精确到毫秒的场合先 {@code truncatedTo(MILLIS)}，理由见那条 DATETIME(3) 的账）
     * @return 插进去的那一行（id 已由数据库回填，并已记进清理名单）
     */
    private PendingConfirm seedLedger(Scene target, String toolCallId, String messageId, String status,
                                     LocalDateTime expiresAt) {
        PendingConfirm row = new PendingConfirm();
        row.setConversationId(target.conversationId());
        row.setAgentId(target.agentId());
        row.setUserId(target.userId());
        row.setToolCallId(toolCallId);
        row.setToolName(AgentPermissions.PERSONA_TOOL);
        row.setProposed(JSONUtil.toJsonStr(Map.of("id", toolCallId, "name", AgentPermissions.PERSONA_TOOL,
            "input", Map.of("age", 33, "expect_age", target.age()))));
        row.setStatus(status);
        row.setMessageId(messageId);
        row.setExpiresAt(expiresAt);
        assertThat(pendingMapper.insert(row)).as("账本行没插进去，后面比的都是空").isEqualTo(1);
        pendingIds.add(row.getId());
        return row;
    }

    /**
     * 按 id 把 {@code expires_at} 挪到某个时刻（回收器那笔账要一行"真卡片但已到点"的行，
     * 而 {@code openCard} 只给 {@code now+30min}；走裸 JDBC 而不是重插，是为了让那一行仍然是
     * 生产代码开出来的形状）。
     *
     * @param rowId 账本 id
     * @param at    挪到哪一刻（用 {@code Timestamp} 递，避免 DATETIME(3) 那一位被驱动折成秒）
     * @throws SQLException 挪不动
     */
    private void pushExpiresAt(long rowId, LocalDateTime at) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                 "UPDATE cue_pending_confirm SET expires_at = ? WHERE id = ?")) {
            ps.setTimestamp(1, Timestamp.valueOf(at));
            ps.setLong(2, rowId);
            assertThat(ps.executeUpdate()).as("那一行不在了？").isEqualTo(1);
        }
    }

    /**
     * 把真表里那一格的 {@code DATETIME(3)} 读回成 Java 的本地时刻（{@code Timestamp#toLocalDateTime}）。
     *
     * <p>这就是那条"存取一致"的账用的读法：写入方是 Java 时钟（{@code openCard} 的
     * {@code LocalDateTime.now().plusMinutes(TTL)} 与我这里种的 {@code now±1min}），读回方也是 Java 时钟，
     * 中间那一趟必须不整体偏移。
     *
     * @param rowId 账本 id
     * @return 存进去再取出来的那一刻
     * @throws SQLException 读不到
     */
    private LocalDateTime storedExpiresAt(long rowId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                 "SELECT expires_at FROM cue_pending_confirm WHERE id = ?")) {
            ps.setLong(1, rowId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("账本行不见了").isTrue();
                return rs.getTimestamp("expires_at").toLocalDateTime();
            }
        }
    }

    /**
     * 交给<b>真轮询器</b>领走一条 QUEUED 任务并跑到终态（claim → runner → succeed/fail 是生产唯一的收尾路径）。
     *
     * <p>要它而不是自己 {@code runner.run(task)} 的原因：本类有两笔账要看"这一轮到底<b>失败</b>成什么样"
     * ——跨租户撞号在用户那侧的结局不是异常栈，而是 {@code cue_task} 那一行落成 FAILED 且
     * {@code error} 里带着 1062 的原话。只有轮询器会写那一格。
     *
     * <p>调用前队列里必须只有这一条 QUEUED（{@code selectClaimableId} 取的是 seq 最小的队首，
     * 领错人就是拿别人的回合来断言），这条在这里断言而不是靠约定。
     *
     * @param taskId   要它领走的那条
     * @param expected 期望的终态
     * @return 读回来的终态
     * @throws SQLException       读不到那一行
     * @throws InterruptedException 等收尾时被中断（环境问题）
     */
    private String runThroughPoller(long taskId, String expected) throws SQLException, InterruptedException {
        assertThat(forensics.count("SELECT COUNT(*) FROM cue_task WHERE status = ?", TaskStates.QUEUED))
            .as("轮询器按 seq 取队首：进这一句之前队列里只该有本类刚排的那一条")
            .isEqualTo(1);
        taskPoller.poll();
        long deadline = System.currentTimeMillis() + 30_000L;
        String status = forensics.scalar("SELECT status FROM cue_task WHERE id = ?", taskId);
        while ((TaskStates.QUEUED.equals(status) || TaskStates.RUNNING.equals(status))
            && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
            status = forensics.scalar("SELECT status FROM cue_task WHERE id = ?", taskId);
        }
        assertThat(status).as("真轮询器没把它收成 " + expected).isEqualTo(expected);
        return status;
    }

    /**
     * @param messageId 卡片消息 id
     * @return 那张卡片此刻在真 Mongo 里的 status（端上显示的就是它）
     */
    private String cardStatus(String messageId) {
        return JSONUtil.parseObj(cardDocument(messageId).getString("content")).getStr("status");
    }

    /**
     * 同一次模型回复里递<b>两个</b> {@code agent_update_persona} 提议（派发补充 §4 第 6 条的输入形状；
     * 形状照 {@code AgentReplyResumeTest#twoProposals}）。
     *
     * @param first   第一块的 id 与参数
     * @param second  第二块的 id 与参数
     * @return 一条 content 里带两个 ToolUseBlock 的回复
     */
    private static ChatResponse twoProposals(Map.Entry<String, Map<String, Object>> first,
                                            Map.Entry<String, Map<String, Object>> second) {
        return ChatResponse.builder().id("r-two")
            .content(List.of(toolUseBlock(first.getKey(), first.getValue()),
                toolUseBlock(second.getKey(), second.getValue())))
            .finishReason("tool_calls").build();
    }


    @Test
    void 点头之后框架恢复执行并真的改了库里那一行() throws Exception {
        // 脚本模型抄的 expect_age 就是库里的现值：复核放行，工具方法体才跑得下去
        String toolCallId = "tc-t11-allow-" + System.nanoTime();
        PendingConfirm row = park(scene, toolCallId, Map.of("age", 33, "expect_age", scene.age()));
        Document card = cardDocument(row.getMessageId());
        assertThat(JSONUtil.parseObj(card.getString("content")).getStr("status"))
            .as("卡片此刻该是待确认").isEqualTo(ConfirmStates.PENDING);
        assertThat(JSONUtil.parseObj(card.getString("content")).getStr("toolCallId"))
            .as("卡片说得出它对应哪次调用").isEqualTo(toolCallId);

        confirmService.decide(scene.userId(), toolCallId, true);

        assertThat(ledgerStatus(row.getId())).as("真 SQL 认领：PENDING → ALLOWED").isEqualTo(ConfirmStates.ALLOWED);
        AgentTask resume = confirmTask(scene.userId(), row.getId(), card.getLong("seq"));

        when(modelFactory.create(any())).thenReturn(new ScriptedModels(round -> text("改好了，我现在 33 岁")));
        runner.run(resume);

        assertThat(personaColumns(scene.agentId()).get("age"))
            .as("恢复那一轮 PersonaTools 真的写了 cue_agent 这一列").isEqualTo("33");
        assertThat(ledgerStatus(row.getId())).isEqualTo(ConfirmStates.ALLOWED);
        // 工具跑完 Agent 接着推理，那句定稿就是本轮产出，写回的是同一条会话
        assertThat(lastMessageOfType(scene, "TEXT").getString("content")).isEqualTo("改好了，我现在 33 岁");
        // 恢复轮重新落库的状态里还认得那次调用：跨任务读回同一格、并按 id 配对上，是这一条的前提。
        // "工具真的跑了"不由这里证明——证明它是上面那句 cue_agent 的列值（真库上的写入）。
        assertThat(persistedState(scene.sessionKey())).contains(toolCallId);
        assertThat(JSONUtil.parseObj(cardDocument(row.getMessageId()).getString("content"))
            .getStr("status")).as("卡片跟着账本置灰").isEqualTo(ConfirmStates.ALLOWED);

        System.out.println("PersonaConfirmLiveTest[allow] 库=" + messageWriter.database().getName()
            + " agent=" + personaColumns(scene.agentId()) + " 账本状态=" + ledgerStatus(row.getId())
            + " 卡片content=" + cardDocument(row.getMessageId()).getString("content")
            + " 恢复任务seq=" + resume.getSeq() + " 会话格长度=" + persistedState(scene.sessionKey()).length());
    }

    @Test
    void 用户拒绝时库里一个字都不改而那句解释照写() throws Exception {
        String toolCallId = "tc-t11-deny-" + System.nanoTime();
        PendingConfirm row = park(scene, toolCallId, Map.of("age", 44, "expect_age", scene.age()));
        Map<String, Object> before = personaColumns(scene.agentId());
        Document card = cardDocument(row.getMessageId());

        confirmService.decide(scene.userId(), toolCallId, false);

        assertThat(ledgerStatus(row.getId())).isEqualTo(ConfirmStates.DENIED);
        AgentTask resume = confirmTask(scene.userId(), row.getId(), card.getLong("seq"));

        when(modelFactory.create(any())).thenReturn(new ScriptedModels(round -> text("好的，那我不动你的设定")));
        runner.run(resume);

        assertThat(personaColumns(scene.agentId())).as("DENIED 那一轮工具方法体一次都不许进").isEqualTo(before);
        assertThat(personaColumns(scene.agentId()).get("age")).isEqualTo(String.valueOf(scene.age()));
        // DENIED 交给框架按拒绝走完：它自己往上下文里补一条 DENIED 工具结果，Agent 看着那句拒绝继续推理。
        // 大小写同 asking 那条：状态表里存的是序列化后的小写名，而 ToolResultState.DENIED 是 Java 侧的名字。
        assertThat(persistedState(scene.sessionKey())).contains(toolCallId).containsIgnoringCase("denied");
        assertThat(lastMessageOfType(scene, "TEXT").getString("content"))
            .as("拒绝也要有回话：那句解释就是本轮产出（spec §4.3 第二行）").isEqualTo("好的，那我不动你的设定");
        assertThat(JSONUtil.parseObj(cardDocument(row.getMessageId()).getString("content"))
            .getStr("status")).isEqualTo(ConfirmStates.DENIED);

        System.out.println("PersonaConfirmLiveTest[deny] agent=" + personaColumns(scene.agentId())
            + " 账本状态=" + ledgerStatus(row.getId())
            + " 卡片content=" + cardDocument(row.getMessageId()).getString("content"));
    }

    /**
     * {@code expect_*} 对不上时提议作废而库不动——而且这次是"用户已经点了同意"<b>之后</b>才发现的。
     *
     * <p>这一段正是它只能在这里证的东西：守卫放行（挂起的调用仍在状态里）、框架按 id 配对上、
     * 工具方法体<b>真的执行了</b>，是 {@code PersonaTools} 自己比对了现值之后拒绝写入的。
     * 于是三条线索各指一处：账本 ALLOWED（用户确实点过）、状态里带着那句 {@code expect_mismatch}
     * 的工具结果（方法体确实进了）、{@code cue_agent} 仍是旧值（确实没写）。
     * 单测层只钉得住最后一句的返回值，看不见"确实进了方法体"这件事。
     */
    @Test
    void expect_对不上时提议作废而库不动() throws Exception {
        String toolCallId = "tc-t11-stale-" + System.nanoTime();
        // expect_age 故意给一个错的数：库里的现值是 scene.age()，脚本模型抄的是 1
        PendingConfirm row = park(scene, toolCallId, Map.of("age", 55, "expect_age", 1));
        Map<String, Object> before = personaColumns(scene.agentId());
        Document card = cardDocument(row.getMessageId());

        confirmService.decide(scene.userId(), toolCallId, true);

        assertThat(ledgerStatus(row.getId())).as("点头本身是有效动作，与后面比没比对上无关")
            .isEqualTo(ConfirmStates.ALLOWED);
        AgentTask resume = confirmTask(scene.userId(), row.getId(), card.getLong("seq"));

        when(modelFactory.create(any())).thenReturn(new ScriptedModels(round -> text("我看到的年纪不对，先不改了")));
        runner.run(resume);

        assertThat(personaColumns(scene.agentId())).as("复核挡下来之后库里一个字都没变").isEqualTo(before);
        assertThat(persistedState(scene.sessionKey()))
            .as("工具结果没进状态就说明方法体压根没跑，那这一条证的就不是复核而是别的事")
            .contains("expect_mismatch");

        System.out.println("PersonaConfirmLiveTest[stale-expect] agent=" + personaColumns(scene.agentId())
            + " 账本状态=" + ledgerStatus(row.getId())
            + " 工具结果片段=" + toolResultSnippet(persistedState(scene.sessionKey())));
    }

    /**
     * 把某条会话的账本行原样读回来进证据行（多卡那一条要看的是"每一张卡各自是什么状态"，
     * 不是某一个 id 的状态）。
     *
     * @param conversationId 会话 id
     * @return {@code tool_call_id|status|message_id|expires_at} 逐行拼起来的一串
     * @throws SQLException 读不到
     */
    private String ledgerShape(String conversationId) throws SQLException {
        return forensics.query("SELECT tool_call_id, status, message_id, expires_at FROM cue_pending_confirm"
            + " WHERE conversation_id = ? ORDER BY id", conversationId).toString();
    }

    /**
     * @param conversationId 会话 id
     * @return 这条会话在 {@code cue_task} 里的全部行（类型、状态、挂的账本、排队键、error 原文）
     * @throws SQLException 读不到
     */
    private String taskShape(String conversationId) throws SQLException {
        return forensics.query("SELECT id, trigger_type, status, pending_confirm_id, seq, error FROM cue_task"
            + " WHERE conversation_id = ? ORDER BY seq, id", conversationId).toString();
    }

    /**
     * 为第二部分的一条用例再开一套属于<b>别人</b>的场景（档案 + 会话 + 触发消息）。
     *
     * @param age 他那一份档案的年纪
     * @return 那套场景
     */
    private Scene otherScene(int age) {
        return seedScene(OTHER_USER_ID, age);
    }

    /**
     * 越权那一笔账（派发补充 §4 第 1 条，Task 5 的 {@code .eq(Agent::getUserId, …)}）。
     *
     * <p><b>为什么这里是直接构造 {@link PersonaTools} 而不是让框架跑一轮</b>：框架那条路在
     * {@code AgentReplyService#run} 的第一句就按 {@code (id, user_id)} 读档案，读不到
     * （"智能体不存在或不属于该用户"）压根走不到工具，于是那条 UPDATE 永远不发——
     * 真库上唯一能走到"别人的 agentId + 自己的 userId"这格的就是工具对象本身，
     * 而 {@code SandboxToolFactory} 递给它的正是同一份 {@code (agentMapper, snapshot, context)}。
     *
     * <p>反面证据一起给：同一个工具类、同一张真表，把归属换成<b>正主</b>时那一行真的改得动。
     * 少了这条正控制，"0 行"可能只是 WHERE 里任何一处写错，而不是归属挡住了。
     */
    @Test
    void 拿着别人的档案去改时一行都改不到而正主改得动() throws Exception {
        SqlForensics.Capture sql = forensics.capture(AgentMapper.class, true);
        long foreignId = seedAgent(OTHER_USER_ID, 41);
        Agent foreign = agentMapper.selectById(foreignId);
        assertThat(foreign).as("别人那一行没读回来，后面比的是空").isNotNull();
        Map<String, Object> before = personaColumns(foreignId);

        PersonaTools crossUser = new PersonaTools(agentMapper, foreign,
            new SandboxCallContext(foreignId, scene.userId(), 0L, scene.conversationId()));
        String crossed = crossUser.updatePersona(null, 42, null, null, null, foreign.getAge(), null, null);

        assertThat(JSONUtil.parseObj(crossed).getBool("ok")).as("越权这一次不许报成功").isFalse();
        assertThat(JSONUtil.parseObj(crossed).getStr("reason")).isEqualTo("agent_gone");
        assertThat(personaColumns(foreignId)).as("别人那一行一个字都不许动").isEqualTo(before);
        assertThat(forensics.scalar("SELECT age FROM cue_agent WHERE id = ?", foreignId)).isEqualTo("41");
        String crossUpdate = forensics.statement(sql, "UPDATE cue_agent");
        // 谓词段按段取（fix round 1 第 6 条）：直接从 lastIndexOf("WHERE") 截到结尾会把 Parameters 那一段
        // 也算进"谓词"，那时 contains/doesNotContain 断的就不是 WHERE 里的条件而是参数值
        assertThat(SqlForensics.whereTail(crossUpdate))
            .as("WHERE 里必须两列都在：只按 id 改就是允许拿别人的 id 改别人的档案")
            .contains("user_id");
        assertThat(SqlForensics.affectedRows(crossUpdate)).as("真库上受影响的行数").isEqualTo("0");

        Agent mine = agentMapper.selectById(scene.agentId());
        PersonaTools owner = new PersonaTools(agentMapper, mine,
            new SandboxCallContext(scene.agentId(), scene.userId(), 0L, scene.conversationId()));
        String changed = owner.updatePersona(null, 37, null, null, null, mine.getAge(), null, null);

        assertThat(JSONUtil.parseObj(changed).getBool("ok")).isTrue();
        assertThat(forensics.scalar("SELECT age FROM cue_agent WHERE id = ?", scene.agentId())).isEqualTo("37");
        assertThat(SqlForensics.affectedRows(forensics.statement(sql, "UPDATE cue_agent"))).isEqualTo("1");

        System.out.println("PersonaConfirmLiveTest[t5-cross-user] 越权回包=" + crossed
            + " 越权那条语句=" + crossUpdate + " 越权后别人那一行=" + personaColumns(foreignId)
            + " 正主那条语句=" + forensics.statement(sql, "UPDATE cue_agent") + " 正主那一行=" + personaColumns(scene.agentId()));
    }

    /**
     * Task 6 那笔账（派发补充 §4 第 2 条）：<b>回填之前</b>那个 {@code message_id=""} 的行形状，
     * 由生产代码 {@code ConfirmService#openCard} 在真表上插出来过一次，并被真表原样收下来。
     *
     * <p>part A 的三条流程证明的是"回填<em>之后</em>读回来非空"，这一条钉的是另一半：
     * {@code openCard} 的顺序是"插账本 → append 卡片 → 回填"，把会话文档抽掉就让第二步在真库上抛
     * （{@code MessageWriter#append} 读不到会话就 fail-fast），第一步那条 INSERT 已经按 autocommit 落了，
     * 于是账上留下的正是"回填之前"的那一行——不是我手搓的一行假形状。
     *
     * <p>顺带把 Task 8 对这一档行的处置钉在真库上：端上点它走的是"确认请求不存在"，
     * 而不是拿空串去 {@code new ObjectId("")} 炸一个解析错误，也不许为它排恢复任务。
     */
    @Test
    void 卡片没落成的那一行真的以空串message_id插在真表上() throws Exception {
        String toolCallId = "tc-t11-residue-" + System.nanoTime();
        SqlForensics.Capture sql = forensics.capture(PendingConfirmMapper.class, true);
        when(modelFactory.create(any())).thenReturn(new ScriptedModels(round ->
            proposal(toolCallId, Map.of("age", 33, "expect_age", scene.age()))));
        AgentTask turn = taskQueue.enqueue(scene.agentId(), scene.userId(), scene.conversationId(),
            scene.triggerSeq());
        taskIds.add(turn.getId());
        messageWriter.conversations().deleteOne(eq("_id", new ObjectId(scene.conversationId())));

        assertThatThrownBy(() -> runner.run(turn)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("会话不存在");

        long rowId = Long.parseLong(forensics.scalar(
            "SELECT id FROM cue_pending_confirm WHERE tool_call_id = ?", toolCallId));
        pendingIds.add(rowId);
        assertThat(forensics.scalar("SELECT status FROM cue_pending_confirm WHERE id = ?", rowId))
            .isEqualTo(ConfirmStates.PENDING);
        assertThat(forensics.scalar("SELECT message_id FROM cue_pending_confirm WHERE id = ?", rowId)).isEmpty();
        // 空串而不是 NULL：那一列 NOT NULL 且没有默认值，写成 null 就是真库上的 ERROR 1364
        assertThat(forensics.scalar("SELECT CHAR_LENGTH(message_id) FROM cue_pending_confirm WHERE id = ?", rowId))
            .isEqualTo("0");
        assertThat(forensics.scalar("SELECT ISNULL(message_id) FROM cue_pending_confirm WHERE id = ?", rowId))
            .as("这一格必须是空串而不是 null")
            .isEqualTo("0");
        assertThat(messageWriter.messages().countDocuments(new Document("conversationId",
            new ObjectId(scene.conversationId())).append("type", "AUTHORIZATION")))
            .as("账本落了、卡片一张都没落——正是 openCard 方法注释里写的第一种残留")
            .isZero();
        String insert = forensics.statement(sql, "INSERT INTO cue_pending_confirm");
        assertThat(insert).as("那条 INSERT 里必须带上 message_id 这一列").contains("message_id");
        assertThat(SqlForensics.affectedRows(insert)).isEqualTo("1");

        assertThatThrownBy(() -> confirmService.decide(scene.userId(), toolCallId, true))
            .isInstanceOf(BizException.class).hasMessageContaining("确认请求不存在");
        assertThat(ledgerStatus(rowId)).as("点不动也不许把这一行改成任何东西").isEqualTo(ConfirmStates.PENDING);
        assertThat(resumeTaskCount(rowId)).isZero();

        System.out.println("PersonaConfirmLiveTest[t6-residue] 残留行=" + forensics.query(
            "SELECT id, status, CONCAT('[', message_id, ']') , tool_name FROM cue_pending_confirm WHERE id = ?", rowId)
            + " 那条INSERT=" + insert);
    }

    /**
     * Task 8 那笔账之一（派发补充 §4 第 3 条）：{@code decide} 的 {@code selectOne} 在真库上真带
     * {@code user_id}，别人的 {@code toolCallId} 拿自己的 userId 点不动。
     *
     * <p><b>这一条的承重点是插件缝里那条语句，不是 DEBUG 日志</b>（fix round 1 第 2 条改的就是这里）：
     * 抛 {@code notFound} 这件事本身分不出"SQL 挡的"还是 {@code decide} 里 Java 那第二次归属比对挡的
     * （两层都在，删掉任一层都还响），所以行为断言对 SQL 谓词是<b>盲</b>的。上一版把"那一列在不在"
     * 交给一条按表名取最后一次的日志文本匹配——键松（{@code selectByToolCallId} 那条 {@code @Select}
     * 同样满足它），而且整条断言住在 DEBUG 日志格式里。现在读的是
     * {@link SqlForensics.StatementRecorder}：{@code StatementHandler#prepare} 那一刻的渲染语句与
     * <b>按位的参数值</b>，日志格式改了它照样红。
     *
     * <p>取语句的键是 <b>wrapper 特有的形状</b> {@code AND (tool_call_id = ?}：MyBatis-Plus 把
     * {@code lambdaQuery} 的条件拼成 {@code WHERE deleted=0 AND (…)}，而 {@code @Select} 那条长成
     * {@code WHERE tool_call_id = ? AND user_id = ? AND deleted = 0 LIMIT 1}，两个形状互不覆盖，
     * 所以这里拿到的只会是 {@code decide} 那一条。
     *
     * <p>正控制（{@code 6.7}）在最后：<b>同一个 id 由正主点就点得动</b>。只证"这个 id 对错误的主人被拒"
     * 的话，一个永远返回 notFound 的 {@code decide} 也满足——那一半由正主这一次真认领、真排出恢复任务来挡。
     */
    @Test
    void 别人账上的toolCallId在自己这里点不动而那一行一个字没被改() throws Exception {
        Scene other = otherScene(41);
        String toolCallId = "tc-t11-foreign-" + System.nanoTime();
        PendingConfirm foreign = park(other, toolCallId, Map.of("age", 42, "expect_age", 41));
        String foreignCard = foreign.getMessageId();
        SqlForensics.Capture sql = forensics.capture(PendingConfirmMapper.class, true);
        recorder.clear();

        assertThatThrownBy(() -> confirmService.decide(scene.userId(), toolCallId, true))
            .isInstanceOf(BizException.class).hasMessageContaining("确认请求不存在");

        assertThat(ledgerStatus(foreign.getId())).as("别人那一行的状态没被动").isEqualTo(ConfirmStates.PENDING);
        assertThat(forensics.scalar("SELECT message_id FROM cue_pending_confirm WHERE id = ?", foreign.getId()))
            .isEqualTo(foreignCard);
        assertThat(cardStatus(foreignCard)).as("别人的卡片也还挂着待确认").isEqualTo(ConfirmStates.PENDING);
        assertThat(resumeTaskCount(foreign.getId())).as("点错了人也不该排出恢复任务").isZero();
        // 承重的钉：不靠日志格式的那一条
        SqlForensics.StatementRecorder.Recorded decided = recorder.last("AND (tool_call_id = ?");
        assertThat(decided.sql()).as("这条语句得真是 wrapper 那条（AND (…) 那个形状），否则下面断的就不是它")
            .contains("AND (");
        assertThat(decided.whereTail())
            .as("撤掉 SQL 里那个 .eq(PendingConfirm::getUserId) 必须红在这里：谓词里没有归属，"
                + "别人账上那个 tool_call_id 就会被我的 userId 读出来")
            .contains("user_id");
        assertThat(decided.parameterValues())
            .as("两个参数按位绑对：toolCallId(String) 在前、userId(Long) 在后——"
                + "取的是 MyBatis 递给 PreparedStatement 的那一份，不是打印出来再解析回来的")
            .containsExactly(toolCallId + "(String)", scene.userId() + "(Long)");
        // 同一条语句的日志侧对照（留着，不当承重用）：两条线对不上时这里先红，插件缝那条不会漏
        String select = forensics.statement(sql, "AND (tool_call_id = ?");
        assertThat(SqlForensics.whereTail(select)).contains("user_id");
        assertThat(select).contains(toolCallId + "(String), " + scene.userId() + "(Long)");

        // 正控制：同一个 tool_call_id 交给<b>它的主人</b>点是点得动的。
        // 少了这一半，上面那三条断言可以被一个"永远 notFound"的 decide 一起满足。
        recorder.clear();
        confirmService.decide(OTHER_USER_ID, toolCallId, true);
        SqlForensics.StatementRecorder.Recorded ownerQuery = recorder.last("AND (tool_call_id = ?");
        assertThat(ownerQuery.parameterValues())
            .as("正主那一次问的确实是同一个 id 加上<b>他的</b>归属")
            .containsExactly(toolCallId + "(String)", OTHER_USER_ID + "(Long)");
        assertThat(ledgerStatus(foreign.getId())).as("正主一点就认领成功——上面那句 notFound 不是恒不命中")
            .isEqualTo(ConfirmStates.ALLOWED);
        AgentTask resume = confirmTask(OTHER_USER_ID, foreign.getId(),
            cardDocument(foreignCard).getLong("seq"));
        assertThat(cardStatus(foreignCard)).isEqualTo(ConfirmStates.ALLOWED);

        System.out.println("PersonaConfirmLiveTest[t8-foreign-decide] 别人的行="
            + forensics.query("SELECT id, user_id, status FROM cue_pending_confirm WHERE id = ?", foreign.getId())
            + " 我递进去的归属=" + scene.userId() + " 插件缝里的语句=" + decided.sql()
            + " 按位参数=" + decided.parameterValues() + " 日志侧对照=" + select
            + " 正控制：主人=" + OTHER_USER_ID + " 认领后=" + ledgerStatus(foreign.getId())
            + " 恢复任务 id=" + resume.getId());
    }

    /**
     * Task 8 那笔账之二：{@code uk_tool_call} 在真表上挡住第二次同 id 的插入。
     *
     * <p>这一条只<b>量</b>键的形状，不改键：V3 那条唯一键是<b>单列</b>全局唯一
     * （{@code UNIQUE KEY uk_tool_call (tool_call_id)}），所以"另一个人在同一时刻挂着同一个
     * {@code tool_call_id}"在库层面开不出第二行——跨租户撞号的后果见那条 FAILED 的账。
     * 要不要把它换成 {@code (tool_call_id, user_id)} 是活 Schema 的决定，归开发者，不在本轮范围。
     */
    @Test
    void 同一个tool_call_id第二次插入被全局唯一键挡在别人账外() throws Exception {
        String toolCallId = "tc-t11-uk-" + System.nanoTime();
        PendingConfirm mine = park(scene, toolCallId, Map.of("age", 33, "expect_age", scene.age()));
        String myCard = mine.getMessageId();
        Scene other = otherScene(41);

        assertThatThrownBy(() -> pendingMapper.insert(
            ledgerTemplate(other, toolCallId, "", ConfirmStates.PENDING,
                LocalDateTime.now().plusMinutes(30))))
            .isInstanceOf(DuplicateKeyException.class)
            .hasMessageContaining("Duplicate entry")
            .hasMessageContaining("uk_tool_call");

        assertThat(pendingMapper.selectByToolCallId(toolCallId, OTHER_USER_ID)).isNull();
        assertThat(forensics.count("SELECT COUNT(*) FROM cue_pending_confirm WHERE tool_call_id = ?", toolCallId))
            .as("同一个 id 全库只有一行——撞键那一次一行都没插进去").isEqualTo(1);
        assertThat(ledgerStatus(mine.getId())).isEqualTo(ConfirmStates.PENDING);
        assertThat(forensics.scalar("SELECT message_id FROM cue_pending_confirm WHERE id = ?", mine.getId()))
            .isEqualTo(myCard);

        System.out.println("PersonaConfirmLiveTest[t8-uk-tool-call] 撞键后这个 id 的行="
            + forensics.query("SELECT id, user_id, status FROM cue_pending_confirm WHERE tool_call_id = ?", toolCallId));
    }

    /**
     * Task 8 那笔账之三（mock 层唯一钉不住的那一条）：{@code decide} 的 {@code @Transactional} 真回滚。
     *
     * <p>不需要把 {@link MessageWriter} 换成替身（part A §6 那条口子）：认领之后、入队恢复任务之后、
     * 改卡片之前把<b>会话文档</b>从一次性库里抽掉，{@code updateAndPublish} 就在真库上抛
     * {@code IllegalStateException}，而 {@code readCard} 只看消息 {@code _id}，所以认领前一路放行。
     *
     * <p>要看的三件事：账本回到 {@code PENDING}、{@code cue_task} 里<b>没有</b>恢复任务、卡片还停在
     * 待确认。补回会话再点一次还得成——那才是"什么都没发生"而不是"回滚回坏了"。
     */
    @Test
    void 改卡失败时认领与恢复任务一起回滚而补回来再点一次是干净的() throws Exception {
        String toolCallId = "tc-t11-rollback-" + System.nanoTime();
        PendingConfirm row = park(scene, toolCallId, Map.of("age", 33, "expect_age", scene.age()));
        Document conversation = messageWriter.conversations()
            .find(eq("_id", new ObjectId(scene.conversationId()))).first();
        assertThat(conversation).isNotNull();
        String cardBefore = cardDocument(row.getMessageId()).getString("content");

        messageWriter.conversations().deleteOne(eq("_id", new ObjectId(scene.conversationId())));

        assertThatThrownBy(() -> confirmService.decide(scene.userId(), toolCallId, true))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("会话不存在");

        assertThat(ledgerStatus(row.getId()))
            .as("那条 UPDATE 得跟着事务回去").isEqualTo(ConfirmStates.PENDING);
        assertThat(resumeTaskCount(row.getId()))
            .as("恢复任务不许留在队列里等一个已经不存在的交易").isZero();
        assertThat(cardDocument(row.getMessageId()).getString("content"))
            .as("卡片也还在待确认——三方一致").isEqualTo(cardBefore);

        messageWriter.conversations().insertOne(conversation);
        confirmService.decide(scene.userId(), toolCallId, true);

        assertThat(ledgerStatus(row.getId())).isEqualTo(ConfirmStates.ALLOWED);
        AgentTask resume = confirmTask(scene.userId(), row.getId(), cardDocument(row.getMessageId()).getLong("seq"));
        assertThat(cardStatus(row.getMessageId())).isEqualTo(ConfirmStates.ALLOWED);

        System.out.println("PersonaConfirmLiveTest[t8-rollback] 回滚后账本状态=PENDING 恢复任务条数=0"
            + " 卡片原样=" + cardBefore.substring(0, Math.min(60, cardBefore.length()))
            + " 补回会话后一次点成：状态=" + ledgerStatus(row.getId()) + " 恢复任务=" + taskShape(scene.conversationId())
            + "（任务 id=" + resume.getId() + " 已记进清理名单）");
    }

    /**
     * Task 9 那笔账（派发补充 §4 第 4 条）：{@code selectByToolCallId} 的两个 {@code @Param}
     * 真落到 {@code tool_call_id} 与 {@code user_id} 两列，而跨租户撞号的收场是<b>响亮</b>的。
     *
     * <p>顺序：① 真框架在 A（我）的会话上把一次调用挂起来，走<b>真轮询器</b>让它先收尾；
     * ② 同一个 {@code toolCallId} 落到 B 的回合里——这一问 {@code (id, B)} 问不出行
     * （少绑了归属就会借到 A 的行、既不开卡也不报错），于是 {@code openCard} 按 B 新开一行，
     * 而 {@code uk_tool_call} 是全局单列键 ⇒ 那一次 insert 撞 1062 ⇒
     * 轮询器把 B 那条任务收成 {@code FAILED}，{@code error} 里带着原话。
     *
     * <p>这一条同时是"归属漏绑就会静默借行"的反证：借行发生的话，B 的任务会是 SUCCEEDED、
     * 这个 id 仍然只有 1 行、而 B 名下压根没有行——三条都反着。
     */
    @Test
    void 两个坐标真落到两列而跨租户撞号在真库上落成FAILED() throws Exception {
        SqlForensics.Capture sql = forensics.capture(PendingConfirmMapper.class, true);
        SqlForensics.Capture poller = forensics.capture(TaskPoller.class, false);
        String toolCallId = "tc-t11-collide-" + System.nanoTime();

        when(modelFactory.create(any())).thenReturn(new ScriptedModels(round ->
            proposal(toolCallId, Map.of("age", 33, "expect_age", scene.age()))));
        AgentTask turnA = taskQueue.enqueue(scene.agentId(), scene.userId(), scene.conversationId(),
            scene.triggerSeq());
        taskIds.add(turnA.getId());
        runThroughPoller(turnA.getId(), TaskStates.SUCCEEDED);
        PendingConfirm mine = pendingMapper.selectByToolCallId(toolCallId, scene.userId());
        assertThat(mine).as("A 名下行没落出来，第二步就没得撞").isNotNull();
        pendingIds.add(mine.getId());
        String myCard = mine.getMessageId();

        Scene other = otherScene(41);
        when(modelFactory.create(any())).thenReturn(new ScriptedModels(round ->
            proposal(toolCallId, Map.of("age", 42, "expect_age", 41))));
        AgentTask turnB = taskQueue.enqueue(other.agentId(), other.userId(), other.conversationId(),
            other.triggerSeq());
        taskIds.add(turnB.getId());
        runThroughPoller(turnB.getId(), TaskStates.FAILED);

        String error = forensics.scalar("SELECT error FROM cue_task WHERE id = ?", turnB.getId());
        assertThat(error).contains("Duplicate entry").contains("uk_tool_call");
        assertThat(pendingMapper.selectByToolCallId(toolCallId, OTHER_USER_ID))
            .as("B 没借到 A 的行——这一问问不出行才走到后面那次 insert").isNull();
        assertThat(forensics.count("SELECT COUNT(*) FROM cue_pending_confirm WHERE tool_call_id = ?", toolCallId)).isEqualTo(1);
        assertThat(ledgerStatus(mine.getId())).as("A 那一行原样").isEqualTo(ConfirmStates.PENDING);
        assertThat(forensics.scalar("SELECT message_id FROM cue_pending_confirm WHERE id = ?", mine.getId())).isEqualTo(myCard);
        assertThat(messageWriter.messages().countDocuments(new Document("conversationId",
            new ObjectId(other.conversationId())).append("type", "AUTHORIZATION")))
            .as("B 的会话里一张卡都没开出来：响亮失败而不是给他一张指着别人参数的卡").isZero();
        assertThat(SqlForensics.messagesContaining(poller, "任务执行失败"))
            .as("轮询器那句失败 WARN 是「这一轮在队列里留下 FAILED」的一部分证据")
            .isNotEmpty();
        String select = forensics.statement(sql, "cue_pending_confirm WHERE tool_call_id = ?");
        // 这条键认的是 @Select 特有的形状（decide 那条 wrapper 长成 WHERE deleted=0 AND (tool_call_id = ?…），
        // 两个形状互不覆盖），谓词段再按段取
        assertThat(SqlForensics.whereTail(select))
            .contains("tool_call_id").contains("user_id");
        assertThat(select).contains(toolCallId + "(String), " + OTHER_USER_ID + "(Long)");

        System.out.println("PersonaConfirmLiveTest[t9-collision] B 的任务=" + taskShape(other.conversationId())
            + " 这个 id 的全部行=" + forensics.query("SELECT id, user_id, status FROM cue_pending_confirm WHERE tool_call_id = ?",
            toolCallId) + " 那条问=" + select);
    }

    /**
     * Task 10 那笔账之一（派发补充 §4 第 5 条）：{@code selectExpiredPending(now)} 真只收到点的行，
     * 而 {@code DATETIME(3)} 存进取出与 Java 侧时钟对得上。
     *
     * <p>种三行：{@code now-1min} 的 PENDING、{@code now+1min} 的 PENDING、
     * {@code now-2min} 但<b>已终态</b>的那一行（{@code status='PENDING'} 那半个谓词也要在真表上被看见）。
     *
     * <p>{@code DATETIME(3)} 的比较按毫秒精确相等，所以种下去的时刻先 {@code truncatedTo(MILLIS)}：
     * 带微秒的值进 DATETIME(3) 会被 MySQL 舍到毫秒，那时"精确相等"量的就不再是时钟而是舍入规则。
     *
     * <p><b>这一条量的是往返保真，不是跨时钟</b>（fix round 1 第 3 条纠正的就是这句）：写入方与读回方
     * 都是同一个 JVM 时钟（{@code LocalDateTime} → {@code DATETIME(3)} → {@code Timestamp#toLocalDateTime}），
     * 整点后移一个时区会<b>两边一起移</b>、自己抵消，所以"改了时区这条立刻红"那句是过头的。
     * 真正钉跨时钟一致的是 {@code SandboxConstraintTest#会话时区与Java默认时区一致且NOW与Java墙上时间对齐}
     * （它比的是 {@code @@session.time_zone} 与 JVM 默认区、以及库的 {@code NOW(3)} 与 Java 墙上时间），
     * {@code PendingConfirmMapper#selectExpiredPending} 的注释写的也正是这个分工。
     * 这里补一条它自己该钉的：<b>库的 {@code NOW(3)} 与 Java 的 {@code now()} 必须配对</b>（秒级容差）——
     * 上一版只把这两个数印出来让人读，没断言。往返保真 + 配对两条都在，这张表上的 TTL 才既读得准
     * 也比得对。
     */
    @Test
    void 到期那一条查询只收到点的行而DATETIME3与Java时钟存取一致() throws Exception {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
        PendingConfirm due = seedLedger(scene, "tc-t10-due-" + System.nanoTime(), "",
            ConfirmStates.PENDING, now.minusMinutes(1));
        PendingConfirm future = seedLedger(scene, "tc-t10-future-" + System.nanoTime(), "",
            ConfirmStates.PENDING, now.plusMinutes(1));
        PendingConfirm dueButTerminal = seedLedger(scene, "tc-t10-terminal-" + System.nanoTime(), "",
            ConfirmStates.PENDING, now.minusMinutes(2));
        assertThat(pendingMapper.toTerminal(dueButTerminal.getId(), ConfirmStates.ALLOWED, now)).isEqualTo(1);

        List<PendingConfirm> picked = pendingMapper.selectExpiredPending(LocalDateTime.now());

        assertThat(picked).as("只该收到那一条到点且仍未决的行")
            .extracting(PendingConfirm::getId).containsExactly(due.getId());
        assertThat(storedExpiresAt(due.getId())).as("now-1min 存进去再取出来必须还是那一刻（往返不保真就红）")
            .isEqualTo(due.getExpiresAt());
        assertThat(storedExpiresAt(future.getId())).isEqualTo(future.getExpiresAt());
        assertThat(storedExpiresAt(future.getId())).isAfter(LocalDateTime.now());
        assertThat(storedExpiresAt(due.getId())).isBefore(LocalDateTime.now());
        // 两个时钟的配对：库那边（会话时区由 connection-init-sql 设成 palink.time-zone）报的 NOW(3)
        // 必须与 Java 的 now() 是同一个墙上时间，容差 2 秒与 SandboxConstraintTest 那条同口径
        LocalDateTime dbNow = LocalDateTime.parse(forensics.scalar("SELECT NOW(3)").replace(' ', 'T'));
        assertThat(Duration.between(dbNow, LocalDateTime.now()).abs())
            .as("库的 NOW(3) 与 Java 的 now() 差到秒级以上，说明两边已经不是同一个时钟口径了")
            .isLessThan(Duration.ofSeconds(2));

        System.out.println("PersonaConfirmLiveTest[t10-expiry] 时钟 JVM=" + java.util.TimeZone.getDefault().getID()
            + " session_tz=" + forensics.scalar("SELECT @@session.time_zone") + " 库 NOW(3)=" + dbNow
            + " Java now=" + now + " 存进取出 due=" + storedExpiresAt(due.getId())
            + " future=" + storedExpiresAt(future.getId()) + " 被选中=" + picked.size());
    }

    /**
     * Task 10 那笔账之二：入队前那一条 {@code expireStale} 的查询<b>真的不带</b> TTL 条件——
     * 整条会话一起收是它的语义（回收器不是，那条走 {@code expireRow}）。
     *
     * <p>所以要看见的是：一张刚开出来 30 分钟才到点的卡 + 一行离到点还有 24 小时的残留行，
     * 两条都被同一次调用收掉；而<b>另一条会话</b>里哪怕早就到点的行也不被牵连（会话与归属两个条件都在）。
     * 作废不入队也在这里读回来。
     */
    @Test
    void 整会话作废那条查询真不带TTL条件() throws Exception {
        SqlForensics.Capture sql = forensics.capture(PendingConfirmMapper.class, true);
        PendingConfirm parked = park(scene, "tc-t10-stale-card-" + System.nanoTime(),
            Map.of("age", 33, "expect_age", scene.age()));
        PendingConfirm farFuture = seedLedger(scene, "tc-t10-stale-far-" + System.nanoTime(), "",
            ConfirmStates.PENDING, LocalDateTime.now().plusHours(24));
        Scene elsewhere = seedScene(SEED_USER_ID, 30);
        PendingConfirm otherConversation = seedLedger(elsewhere, "tc-t10-stale-elsewhere-" + System.nanoTime(), "",
            ConfirmStates.PENDING, LocalDateTime.now().minusMinutes(5));

        int expired = confirmService.expireStale(scene.conversationId(), scene.userId());

        assertThat(expired).as("这一会话里挂着的两条都算，一条不落").isEqualTo(2);
        assertThat(ledgerStatus(parked.getId())).isEqualTo(ConfirmStates.EXPIRED);
        assertThat(ledgerStatus(farFuture.getId()))
            .as("离到点还有 24 小时也被一起收——这就是「不带 TTL 条件」本体").isEqualTo(ConfirmStates.EXPIRED);
        assertThat(ledgerStatus(otherConversation.getId()))
            .as("另一条会话里早就到点的行不归它管").isEqualTo(ConfirmStates.PENDING);
        assertThat(cardStatus(parked.getMessageId())).isEqualTo(ConfirmStates.EXPIRED);
        assertThat(resumeTaskCount(parked.getId(), farFuture.getId())).as("作废不入队").isZero();
        // 键取 wrapper 特有的形状（AND (conversation_id = ?），不再用"表名 + 最后一条"：
        // 同一张表上本用例还发过 @Select 那条与那条 UPDATE，形状互不覆盖才钉得准（fix round 1 第 2 条的键法）
        String select = forensics.statement(sql, "AND (conversation_id = ?");
        // 认的是 WHERE 那一段（按段取，不把 Parameters 那一截算进谓词）：MyBatis-Plus 的 SELECT 列清单里
        // 本来就有 expires_at 这一列，拿整条语句去说"不带 TTL"量的就不是谓词了
        String where = SqlForensics.whereTail(select);
        assertThat(where).as("那条整会话查询的谓词里压根不该有 expires_at——它就是不过期也一起收")
            .doesNotContain("expires_at");
        assertThat(where).contains("conversation_id").contains("user_id").contains("status");

        System.out.println("PersonaConfirmLiveTest[t10-expire-stale] 会话全部行=" + ledgerShape(scene.conversationId())
            + " 另一条会话=" + ledgerShape(elsewhere.conversationId()) + " 那条查询=" + select);
    }

    /**
     * Task 10 那笔账之三：回收器那一行汇总 INFO 在真行上数得对。
     *
     * <p>五种形状同时在场上，就是为了让"扫到 3 / 覆盖 2 条会话 / 作废 3 / 失败 0"这四个数
     * 每一个都只有一种解释：
     * ① 真卡片一张（手动挪到已到期）；② 空串 {@code message_id} 的残留行（只翻账本，
     * 而且<b>不许</b>留"没能置灰"那句 INFO——短路排在读卡片之前）；
     * ③ 另一条会话里、message_id 合法却读不到消息的行（翻账本 + 那一句 INFO 恰好一次）；
     * ④ 未到点的 PENDING（扫描不许碰）；⑤ 早到点却已终态的行（扫描不许再收第二遍）。
     */
    @Test
    void 回收器那行汇总在真库上数得对() throws Exception {
        SqlForensics.Capture reaper = forensics.capture(ConfirmReaper.class, false);
        SqlForensics.Capture service = forensics.capture(ConfirmService.class, false);
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
        PendingConfirm cardRow = park(scene, "tc-t10-reap-card-" + System.nanoTime(),
            Map.of("age", 33, "expect_age", scene.age()));
        pushExpiresAt(cardRow.getId(), now.minusMinutes(1));
        PendingConfirm blankRow = seedLedger(scene, "tc-t10-reap-blank-" + System.nanoTime(), "",
            ConfirmStates.PENDING, now.minusMinutes(1));
        Scene second = seedScene(SEED_USER_ID, 30);
        PendingConfirm ghostRow = seedLedger(second, "tc-t10-reap-ghost-" + System.nanoTime(),
            new ObjectId().toHexString(), ConfirmStates.PENDING, now.minusMinutes(1));
        PendingConfirm notDue = seedLedger(scene, "tc-t10-reap-notdue-" + System.nanoTime(), "",
            ConfirmStates.PENDING, now.plusMinutes(10));
        PendingConfirm terminal = seedLedger(scene, "tc-t10-reap-terminal-" + System.nanoTime(), "",
            ConfirmStates.ALLOWED, now.minusMinutes(3));

        confirmReaper.sweep();

        assertThat(ledgerStatus(cardRow.getId())).isEqualTo(ConfirmStates.EXPIRED);
        assertThat(ledgerStatus(blankRow.getId())).isEqualTo(ConfirmStates.EXPIRED);
        assertThat(ledgerStatus(ghostRow.getId())).isEqualTo(ConfirmStates.EXPIRED);
        assertThat(ledgerStatus(notDue.getId())).as("没到点的不归它收").isEqualTo(ConfirmStates.PENDING);
        assertThat(ledgerStatus(terminal.getId())).as("已终态的不再收第二遍").isEqualTo(ConfirmStates.ALLOWED);
        assertThat(cardStatus(cardRow.getMessageId())).isEqualTo(ConfirmStates.EXPIRED);
        String summary = SqlForensics.lastLog(reaper, "未决授权回收");
        assertThat(summary).contains("扫到 3 行到期未决").contains("覆盖 2 条会话")
            .contains("作废 3 行").contains("失败 0 行");
        List<String> ungreyed = SqlForensics.messagesContaining(service, "没能置灰");
        assertThat(ungreyed).as("只有③那一行该留这句 INFO（②是空串，短路在读卡片之前）").hasSize(1);
        assertThat(ungreyed.get(0)).contains(String.valueOf(ghostRow.getId()));
        assertThat(resumeTaskCount(cardRow.getId(), blankRow.getId(), ghostRow.getId())).isZero();

        System.out.println("PersonaConfirmLiveTest[t10-reaper] " + summary
            + " 卡片置灰=" + cardStatus(cardRow.getMessageId()) + " 未置灰INFO=" + ungreyed
            + " 两条会话=" + ledgerShape(scene.conversationId()) + " / " + ledgerShape(second.conversationId()));
    }

    /**
     * Task 10 那笔账的补齐（fix round 1 第 4 条）：回收器汇总里 <b>{@code 失败 n 行}</b> 那一支
     * 在真行上走得通。上一版只有 mock 层（{@code ConfirmExpiryTest}）钉着它，报告 §10.1 写"造它需要 mock"
     * ——<b>不需要</b>，用的缝这个类本来就有。
     *
     * <p>现场是 {@code ConfirmService#expireRow} 的后半段：那一行的 {@code message_id} 指向<b>真实卡片
     * 消息</b>（所以 {@code readCard} 读得回来，走的不是"读不回卡片文档"那句 INFO 那一档），
     * 再把那条会话的<b>会话文档</b>抽掉——{@code MessageWriter#updateAndPublish} 第一件事就是按会话 id
     * 读会话，读不到直接抛 {@code IllegalStateException}，而抛出点正落在 {@code ConfirmReaper} 的逐行 try 里，
     * 于是 {@code failed++}。
     *
     * <p>这一支的三条读数缺一条就说不清现场：①汇总里"扫到 1 / 覆盖 1 / <b>作废 0</b> / <b>失败 1</b>"
     * （作废那一格是 0，因为 {@code expireRow} 在 {@code return true} 之前就抛了）；②那一行<b>仍是
     * EXPIRED</b>——逐行 CAS 就是它的持久性单位，这一条没有事务、不回退已经翻动的行；③卡片<b>还停在
     * PENDING</b>，而且这次<b>不许</b>留"没能置灰"那句 INFO（那是"消息读不回来"那一档专用的一句，
     * 这里消息读得回来、是改不出去）。①+②合起来才是"下一轮不会再扫到它，而那张卡永远停在待确认"。
     */
    @Test
    void 回收器里卡片置灰真抛出去的那一行汇总记成失败而账本仍翻成作废() throws Exception {
        SqlForensics.Capture reaper = forensics.capture(ConfirmReaper.class, false);
        SqlForensics.Capture service = forensics.capture(ConfirmService.class, false);
        PendingConfirm row = park(scene, "tc-t10-reap-failed-" + System.nanoTime(),
            Map.of("age", 33, "expect_age", scene.age()));
        pushExpiresAt(row.getId(), LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS).minusMinutes(1));
        String cardBefore = cardStatus(row.getMessageId());
        assertThat(cardBefore).as("抽会话之前这张卡确实是待确认").isEqualTo(ConfirmStates.PENDING);
        // 抽掉会话文档：这一行照样被扫到、卡片照样读得回来，只有"改卡片"那一步在真库上抛
        messageWriter.conversations().deleteOne(eq("_id", new ObjectId(scene.conversationId())));

        confirmReaper.sweep();

        String summary = SqlForensics.lastLog(reaper, "未决授权回收");
        assertThat(summary).as("失败那一支必须真被走到——否则这一档还是只有 mock 钉着")
            .contains("扫到 1 行到期未决").contains("覆盖 1 条会话")
            .contains("作废 0 行").contains("失败 1 行");
        assertThat(SqlForensics.messagesContaining(reaper, "作废未决授权失败"))
            .as("逐行那句 WARN 得能归因到具体那一行")
            .anyMatch(log -> log.contains(String.valueOf(row.getId())));
        assertThat(ledgerStatus(row.getId()))
            .as("账本不回退：CAS 已经落了，下一轮 selectExpiredPending 不会再看见它")
            .isEqualTo(ConfirmStates.EXPIRED);
        assertThat(cardStatus(row.getMessageId()))
            .as("卡片没置灰——端上留下一张假待确认的卡，而这一次没人替它说句话")
            .isEqualTo(cardBefore);
        assertThat(SqlForensics.messagesContaining(service, "没能置灰"))
            .as("「读不回卡片文档」那一档与「改不出去」这一档必须分得开：消息读得回来，所以这句不许出现")
            .isEmpty();
        assertThat(resumeTaskCount(row.getId())).as("作废不入队，失败这一支同样不入队").isZero();

        System.out.println("PersonaConfirmLiveTest[t10-reaper-failed] " + summary
            + " 那一行=" + forensics.query("SELECT id, status, message_id FROM cue_pending_confirm WHERE id = ?",
            row.getId()) + " 卡片 status=" + cardStatus(row.getMessageId())
            + " 会话文档还在=" + (messageWriter.conversations()
            .countDocuments(eq("_id", new ObjectId(scene.conversationId()))) > 0));
    }

    /**
     * brief 的第 4 条用例（part A 没认领的那条）：一张没人答的卡不许把会话冻住。
     *
     * <p>走的是<b>真钩子</b> {@code ConversationServiceImpl#appendUserMessage}——USER 回合唯一的入队点，
     * 它把"先 {@code expireStale} 再 {@code enqueue}"放在同一个 try 里。这里不直接调
     * {@code confirmService.expireStale}：那条只是钩子里的第一步，冻结核验要量的是<b>"少调一步 expireStale"</b>
     * 时框架那条路会不会炸（spec 附录 A#2）。
     *
     * <p><b>"顺序写反"这一半本用例抓不到</b>（fix round 1 第 3 条纠正的就是这句）：这个上下文里三条
     * {@code @Scheduled} 全停着，两条语句之间没有别的执行者去领新任务，测试自己是在 {@code appendUserMessage}
     * 返回之后才跑那条新任务的——先 enqueue 后 expireStale 与反过来，最后落点一样。
     * 顺序本身在单测层由 {@code ConfirmExpiryTest#新消息入队之前先把这条会话的未决作废} 的
     * {@code InOrder} 钉着（那是这条护栏唯一可观察的面）。
     *
     * <p>然后真把那个新回合跑完：这才是"会话没冻住"——新消息进得来、旧卡置灰、下一句回得来，
     * 而框架那句"有 ASKING 却没带 ConfirmResult"的 {@code IllegalStateException} 一次都没出现。
     */
    @Test
    void 有未决卡时新用户消息进得来而旧卡被作废() throws Exception {
        SqlForensics.Capture cardLogs = forensics.capture(ConfirmService.class, false);
        String toolCallId = "tc-t11-freeze-" + System.nanoTime();
        PendingConfirm row = park(scene, toolCallId, Map.of("age", 33, "expect_age", scene.age()));
        int tasksBefore = forensics.count("SELECT COUNT(*) FROM cue_task WHERE conversation_id = ?", scene.conversationId());

        // 这一步本身就是那条"不许抛"的调用：钩子里少调一步 expireStale 时，
        // 框架那句 IllegalStateException / 守卫那句失败会从这一句传出来，用例当场红在这里（顺序见方法注释）。
        MessageVO accepted = conversationService.appendUserMessage(scene.userId(), scene.conversationId(),
            "TEXT", "先别改了，聊点别的");

        // 钉的是"落了号、真的进了这条会话"，不是"VO 带回了 seq"：会话里已有触发的用户消息(1)与那张卡(2)，
        // 所以第三条只能是 3——任何非 null（包括重复号、包括别的会话发回来的号）都过不了这一条
        assertThat(accepted.getSeq()).as("新消息真的落了号、真的进了会话").isEqualTo(3L);
        assertThat(ledgerStatus(row.getId())).as("旧卡在这一问里被作废").isEqualTo(ConfirmStates.EXPIRED);
        assertThat(cardStatus(row.getMessageId())).isEqualTo(ConfirmStates.EXPIRED);
        assertThat(forensics.count("SELECT COUNT(*) FROM cue_task WHERE conversation_id = ?", scene.conversationId()))
            .as("作废不入队，多出来的那一条只能是新消息自己的任务").isEqualTo(tasksBefore + 1);
        long newTaskId = Long.parseLong(forensics.scalar(
            "SELECT id FROM cue_task WHERE conversation_id = ? AND trigger_type = ? AND seq = ?",
            scene.conversationId(), TaskTrigger.USER, accepted.getSeq()));
        taskIds.add(newTaskId);

        when(modelFactory.create(any())).thenReturn(new ScriptedModels(round -> text("好，那我先不动设定")));
        // 这一句直接跑：抛出来就是本用例要红的那个红（框架那句"有 ASKING 却没带 ConfirmResult"的
        // IllegalStateException 会原样从这儿出来），不需要再包一层断言
        runner.run(taskMapper.selectById(newTaskId));
        assertThat(lastMessageOfType(scene, "TEXT").getString("content")).isEqualTo("好，那我先不动设定");

        // 那张已作废的卡此后再点：decide 认它是终态，安静退回（既不动账本也不排恢复任务，
        // 那句"已是终态，忽略这次表态"的 INFO 就是它在服务端留下的唯一痕迹）
        confirmService.decide(scene.userId(), toolCallId, true);
        assertThat(ledgerStatus(row.getId())).isEqualTo(ConfirmStates.EXPIRED);
        assertThat(resumeTaskCount(row.getId())).isZero();
        assertThat(SqlForensics.messagesContaining(cardLogs, "已是终态")).as("终态行点不动这件事要在服务端查得到").hasSize(1);

        System.out.println("PersonaConfirmLiveTest[no-freeze] 旧行=" + ledgerShape(scene.conversationId())
            + " 新消息seq=" + accepted.getSeq() + " 任务=" + taskShape(scene.conversationId())
            + " 会话格长度=" + persistedState(scene.sessionKey()).length());
    }

    /**
     * 派发补充 §4 第 6 条：<b>只测量</b>一次模型回复里挂两个 {@code agent_update_persona} 时框架真实做了什么。
     *
     * <p>这里刻意<b>不</b>把任何"应该怎样"写进断言——判由控制器下。断言只留三处事实锚点
     * （两张卡都开出来了、两个 id 都在状态里、<b>挂起那一轮的 {@code runner.run} 没抛</b>），
     * 其余全部打成可核对的证据行：账本每一行的状态、卡片每一张的 status、{@code cue_agent} 四列、
     * {@code cue_task} 全部行、状态那一格里 asking 出现的次数、脚本模型被问了几次。
     *
     * <p><b>别把这条绿读成"哪都没抛"</b>（fix round 1 第 3 条）：②③两段走的是
     * {@link #answerOneCard}，它把 {@code decide} 与恢复轮的抛出<b>记成证据</b>而不是判失败——
     * 测量就该这样。所以三个锚点里那半句只覆盖 ① 的挂起轮（那一句是裸 {@code runner.run}，
     * 抛了用例就红）。
     *
     * <p>要回答的四个问题是（按输出的三段读）：① 一次回两个提议时是不是开出两张卡；
     * ② 答第一张时框架那一轮跑了什么（批准的那块到底跑没跑、兄弟那块是不是仍挂起、
     * {@code extractPendingToolCalls} 与 {@code runToolBatch} 的真实顺序）；③ 答第二张之后是不是两个都执行了。
     */
    @Test
    void 一次回两个提议时框架真实做了什么只测量不定性() throws Exception {
        Map<String, Object> argsFirst = Map.of("age", 33, "expect_age", scene.age());
        Map<String, Object> argsSecond = Map.of("likes", "手冲咖啡,深夜写代码",
            "expect_likes", String.valueOf(personaColumns(scene.agentId()).get("likes")));
        String first = "tc-t11-two-a-" + System.nanoTime();
        String second = "tc-t11-two-b-" + System.nanoTime();
        SqlForensics.Capture runnerLogs = forensics.capture(AgentReplyService.class, false);
        SqlForensics.Capture cardLogs = forensics.capture(ConfirmService.class, false);

        ScriptedModels turn = new ScriptedModels(round -> round == 1
            ? twoProposals(Map.entry(first, argsFirst), Map.entry(second, argsSecond))
            : text("两个都想改"));
        when(modelFactory.create(any())).thenReturn(turn);
        AgentTask parkTask = taskQueue.enqueue(scene.agentId(), scene.userId(), scene.conversationId(),
            scene.triggerSeq());
        taskIds.add(parkTask.getId());
        runner.run(parkTask);

        List<PendingConfirm> rows = pendingMapper.selectList(Wrappers.<PendingConfirm>lambdaQuery()
            .in(PendingConfirm::getToolCallId, List.of(first, second)));
        rows.forEach(row -> pendingIds.add(row.getId()));
        // 事实锚点①：一次回两个提议，账上就是两行、会话里就是两张卡（openCard 那一问是按 id 各问一次）
        assertThat(rows).extracting(PendingConfirm::getToolCallId).containsExactlyInAnyOrder(first, second);
        assertThat(persistedState(scene.sessionKey())).contains(first).contains(second);
        System.out.println("PersonaConfirmLiveTest[multi-card][① 挂起后] 模型被问=" + turn.calls.get()
            + " 账本=" + ledgerShape(scene.conversationId())
            + " 任务=" + taskShape(scene.conversationId())
            + " agent=" + personaColumns(scene.agentId())
            + " 卡片状态=" + rows.stream().map(r -> cardStatus(r.getMessageId())).toList()
            + " 状态里asking次数=" + countOccur(persistedState(scene.sessionKey()), "asking")
            + " 挂起日志=" + SqlForensics.messagesContaining(runnerLogs, "本轮挂起等确认")
            + " 复用日志=" + SqlForensics.messagesContaining(cardLogs, "已经有账本行"));

        // ② 只答第一张（answerOneCard 把"表态 + 跑恢复轮 + 如实记下收场"合成一段，抛出去的东西是证据不是失败）
        System.out.println("PersonaConfirmLiveTest[multi-card][② 答第一张] "
            + answerOneCard(rows, first, "第一张答完了")
            + " 账本=" + ledgerShape(scene.conversationId())
            + " 任务=" + taskShape(scene.conversationId())
            + " agent=" + personaColumns(scene.agentId())
            + " 卡片数=" + messageCount(scene, "AUTHORIZATION")
            + " 状态里asking次数=" + countOccur(persistedState(scene.sessionKey()), "asking")
            + " 挂起日志=" + SqlForensics.messagesContaining(runnerLogs, "本轮挂起等确认")
            + " 复用日志=" + SqlForensics.messagesContaining(cardLogs, "已经有账本行"));

        // ③ 再答第二张
        System.out.println("PersonaConfirmLiveTest[multi-card][③ 答第二张] "
            + answerOneCard(rows, second, "第二张也答完了")
            + " 账本=" + ledgerShape(scene.conversationId())
            + " 任务=" + taskShape(scene.conversationId())
            + " agent=" + personaColumns(scene.agentId())
            + " 卡片数=" + messageCount(scene, "AUTHORIZATION")
            + " 状态里asking次数=" + countOccur(persistedState(scene.sessionKey()), "asking")
            + " 挂起日志=" + SqlForensics.messagesContaining(runnerLogs, "本轮挂起等确认")
            + " 恢复日志=" + SqlForensics.messagesContaining(runnerLogs, "恢复挂起的调用"));
    }

    /**
     * 多卡测量用的一小段："答某一张 → 把 {@code decide} 排出来的恢复任务跑掉 → 如实记下它到底跑到哪儿"。
     *
     * <p>抛出去的东西记进证据行而不是判失败：这条用例是<b>测量</b>，"该不该这样收场"由控制器判
     * （派发补充 §4 第 6 条）。包括三种都要看得见的收场：decide 自己退回来（那一块已经不是 PENDING）、
     * 压根没排出恢复任务、恢复轮跑到一半抛。
     *
     * @param rows        ① 那一段读回来的账本行
     * @param toolCallId  这次答哪一块
     * @param replyText   恢复轮脚本模型的定稿正文
     * @return 一段可核对的证据（表态前后的状态、恢复任务条数、跑完还是抛出、模型被问几次与上下文条数）
     * @throws SQLException 读账本/任务读不到——那是环境问题
     */
    private String answerOneCard(List<PendingConfirm> rows, String toolCallId, String replyText)
        throws SQLException {
        long pendingId = idOf(rows, toolCallId);
        String before = ledgerStatus(pendingId);
        String decideOutcome = "decide 正常返回";
        try {
            confirmService.decide(scene.userId(), toolCallId, true);
        }
        catch (RuntimeException ex) {
            decideOutcome = "decide 抛出 " + ex.getClass().getName() + "：" + ex.getMessage();
        }
        String after = ledgerStatus(pendingId);
        int taskCount = resumeTaskCount(pendingId);
        ScriptedModels resume = new ScriptedModels(round -> text(replyText));
        String runOutcome = "没有恢复任务可跑";
        if (taskCount == 1) {
            AgentTask task = taskMapper.selectOne(Wrappers.<AgentTask>lambdaQuery()
                .eq(AgentTask::getPendingConfirmId, pendingId)
                .eq(AgentTask::getUserId, scene.userId()));
            taskIds.add(task.getId());
            when(modelFactory.create(any())).thenReturn(resume);
            try {
                runner.run(task);
                runOutcome = "恢复轮跑完";
            }
            catch (RuntimeException ex) {
                runOutcome = "恢复轮抛出 " + ex.getClass().getName() + "：" + ex.getMessage();
            }
        }
        else if (taskCount > 1) {
            runOutcome = "恢复任务有 " + taskCount + " 条（不是一条），这里不猜它为什么";
        }
        return "表态前=" + before + " " + decideOutcome + " 表态后=" + after
            + " 恢复任务条数=" + taskCount + " " + runOutcome
            + " 恢复轮模型被问=" + resume.calls.get() + " 次 上下文条数=" + sizes(resume);
    }

    /**
     * @param text 要数的串
     * @param needle 被数的片段
     * @return 出现次数（多卡那条要看状态里还挂着几个 asking）
     */
    private static int countOccur(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }

    /**
     * @param target 哪套场景
     * @param type   消息类型
     * @return 这条会话里该类型消息的条数
     */
    private long messageCount(Scene target, String type) {
        return messageWriter.messages().countDocuments(new Document("conversationId",
            new ObjectId(target.conversationId())).append("type", type));
    }

    /**
     * @param rows {@link #twoProposals} 之后读回来的账本行
     * @param toolCallId 要哪一块
     * @return 那一块的账本 id
     */
    private static long idOf(List<PendingConfirm> rows, String toolCallId) {
        return rows.stream().filter(row -> toolCallId.equals(row.getToolCallId())).findFirst()
            .orElseThrow(() -> new AssertionError("账上没有这一块：" + toolCallId)).getId();
    }


    /**
     * @param model 脚本模型
     * @return 每次被调用时框架递进去的上下文条数（多卡测量要看的是"第二次的上下文里有没有第一批的工具结果"）
     */
    private static List<Integer> sizes(ScriptedModels model) {
        List<Integer> sizes = new ArrayList<>();
        for (List<io.agentscope.core.message.Msg> round : model.rounds) {
            sizes.add(round.size());
        }
        return sizes;
    }

    /**
     * 一条 {@code cue_pending_confirm} 的行形状（撞键那一条要"另一归属、同 id"的一行去插）。
     *
     * @param target     挂在谁的场景上
     * @param toolCallId 那个 id
     * @param messageId  卡片消息 id（空串=残留行）
     * @param status     状态
     * @param expiresAt  到期时刻
     * @return 只<b>没插</b>的那一行
     */
    private PendingConfirm ledgerTemplate(Scene target, String toolCallId, String messageId, String status,
                                         LocalDateTime expiresAt) {
        PendingConfirm row = new PendingConfirm();
        row.setConversationId(target.conversationId());
        row.setAgentId(target.agentId());
        row.setUserId(target.userId());
        row.setToolCallId(toolCallId);
        row.setToolName(AgentPermissions.PERSONA_TOOL);
        row.setProposed(JSONUtil.toJsonStr(Map.of("id", toolCallId, "name", AgentPermissions.PERSONA_TOOL,
            "input", Map.of("age", 42))));
        row.setStatus(status);
        row.setMessageId(messageId);
        row.setExpiresAt(expiresAt);
        return row;
    }

    /**
     * 只为把证据行缩到看得境：状态全文里第一条提到 {@code expect_mismatch} 的那一段。
     *
     * @param state 状态 JSON 全文
     * @return 那一段；找不到时返回串的前 400 字，好让报告里看得见到底存成了什么样
     */
    private static String toolResultSnippet(String state) {
        int at = state.indexOf("expect_mismatch");
        if (at < 0) {
            return state.substring(0, Math.min(400, state.length()));
        }
        return state.substring(Math.max(0, at - 120), Math.min(state.length(), at + 120));
    }

    /**
     * 删净本类种的每一行：MySQL 按记下的 id 精确物理删（账本、任务、档案、状态格），
     * Mongo 按记下的会话 id 删（消息 + 会话文档）。断言失败也照跑，所以放在 {@code @AfterEach}。
     * 真被打断没删成也不影响开发者的库：一次性容器 {@code docker rm -f} 就没了，
     * Mongo 那几行在 {@value #THROWAWAY_DATABASE} 里，{@code dropDatabase()} 一起收。
     *
     * <p><b>三个阶段各自兜住，一个抛了不撤销其余</b>（fix round 1 第 6 条）：上一版是顺序裸跑的，
     * Mongo 那一段一抛，MySQL 那一段就跳过，残行留给下一遍——而下一遍的 {@code runThroughPoller}
     * 会因为"队列里只该有一条 QUEUED"这条前置断言<b>因为错的原因</b>红（报告 §11.1 踩过一次）。
     * 顺序也换了：<b>MySQL 最先</b>，因为 {@code uk_tool_call} 那条与队列计数那几条断言都住在 MySQL 上。
     * 兜住不等于吞掉：三个阶段的抛出借 {@code addSuppressed} 一起报出去，清理失败照样响。
     */
    @AfterEach
    void cleanUp() {
        List<Throwable> failures = new ArrayList<>();
        // 日志接管最先还原（level、additive、appender 三样）：DEBUG 压给 mapper 之后不留回去，
        // 后面每一个测试类都会把自己的 SQL 也吐进控制台，那就是"新噪音"——它跟数据没关系，所以不参与排序。
        runQuietly(failures, "还原日志接管", forensics == null ? null : forensics::releaseCaptures);
        runQuietly(failures, "MySQL：账本/任务/档案/状态格", this::deleteMySqlRows);
        runQuietly(failures, "Mongo：消息与会话文档", this::deleteMongoDocuments);
        if (!failures.isEmpty()) {
            AssertionError failure = new AssertionError("清理有 " + failures.size()
                + " 段没做成：下一遍会看见残行，而 runThroughPoller 那条「队列里只有一条 QUEUED」的"
                + "前置断言会因为错的原因红。明细："
                + failures.stream().map(t -> t.getClass().getSimpleName() + ": " + t.getMessage()).toList());
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    /**
     * MySQL 那一段：按记下的 id 物理删三张表，再按 {@code userId:会话 id} 删掉状态格。
     *
     * @throws SQLException 删不掉——"给下一遍留残行"就是在这里发生
     */
    private void deleteMySqlRows() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            deleteByIds(connection, "cue_pending_confirm", pendingIds);
            deleteByIds(connection, "cue_task", taskIds);
            deleteByIds(connection, "cue_agent", seededAgentIds);
            if (!seededSessionKeys.isEmpty()) {
                try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM agentscope_sessions WHERE session_id = ?")) {
                    for (String key : seededSessionKeys) {
                        ps.setString(1, key);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }
        }
        pendingIds.clear();
        taskIds.clear();
        seededAgentIds.clear();
        seededSessionKeys.clear();
    }

    /**  Mongo 那一段：按记下的会话 id 删消息与会话文档（本类从不碰别的会话的文档）。 */
    private void deleteMongoDocuments() {
        for (ObjectId id : seededConversations) {
            messageWriter.messages().deleteMany(new Document("conversationId", id));
            messageWriter.conversations().deleteOne(eq("_id", id));
        }
        seededConversations.clear();
    }

    /** 一个清理阶段：允许抛（{@code deleteByIds} 抛 {@code SQLException}、Mongo 驱动抛任何样）。 */
    private interface CleanupPhase {
        void run() throws Exception;
    }

    /**
     * 一个清理阶段可能抛（连接断了、Mongo primaries 正在选举），但一个阶段抛了不许撤销其余阶段。
     *
     * @param failures 抛出来的东西攒到这里，由 {@link #cleanUp()} 一起报出去
     * @param phase 这一段在做什么（只进失败信息）
     * @param action 这一段；为 null 表示这一段没得做（{@code @BeforeEach} 死在赋值之前）
     */
    private static void runQuietly(List<Throwable> failures, String phase, CleanupPhase action) {
        if (action == null) {
            return;
        }
        try {
            action.run();
        }
        catch (Throwable caught) {
            // 连 Error 也接：这一段的目标是"其余照做"，最后由 cleanUp 把每一次抛都报出去，不吞
            failures.add(new IllegalStateException(phase + " 这一段没做成", caught));
        }
    }

    /**
     * 按 id 精确物理删除（口径照 {@code PersonaSchemaConstraintTest} 的同名方法）：表名是写在代码里的
     * 字面量，值全走占位符，只删本类 INSERT 回填的 id，别人的行一条都碰不到。
     *
     * <p>必须是物理删：这几张表都带 {@code @TableLogic}，走 mapper 只落成 {@code deleted=1} 的残行，
     * 而 {@code uk_tool_call} 是单列全局唯一键——残行会把那个 {@code tool_call_id} 永久占住。
     *
     * @param connection 本上下文的数据源连接（命令行覆盖之后指向一次性容器）
     * @param table      字面量表名
     * @param ids        本类记下并要删掉的 id
     * @throws SQLException 删不掉——"给下一遍留残行"就是在这里发生
     */
    private static void deleteByIds(Connection connection, String table, List<Long> ids) throws SQLException {
        if (ids.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        try (PreparedStatement statement =
                 connection.prepareStatement("DELETE FROM " + table + " WHERE id IN (" + placeholders + ")")) {
            for (int i = 0; i < ids.size(); i++) {
                statement.setLong(i + 1, ids.get(i));
            }
            statement.executeUpdate();
        }
    }
}
