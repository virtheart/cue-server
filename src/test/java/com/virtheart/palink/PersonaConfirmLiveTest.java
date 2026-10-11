package com.virtheart.palink;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.agent.AgentPermissions;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.agent.ConfirmStates;
import com.virtheart.palink.core.agent.TaskQueue;
import com.virtheart.palink.core.agent.TaskStates;
import com.virtheart.palink.core.agent.TaskTrigger;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.assertThat;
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
 * 开发者正在用的库上，而这件事在测试输出里看不见（只写在日志里）。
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
 * 里的那一格。第一次写之前先断言当前上下文真的指着一次性库；覆盖哪天失效，这条会在第一次写之前红。
 *
 * <p><b>三条 @Scheduled 全部停摆</b>（与 {@code MessageWriterLiveTest} 同口径，Ruling 33）：
 * 本类连的是 {@code .env} 那套 Mongo 与一个真数据源，轮询器一轮就会领走真实用户的任务，
 * 沙盒回收器一轮会删真实用户的 Pod，未决授权回收器一轮会把库里过期仍 PENDING 的授权翻成 EXPIRED
 * 并改写那张卡片——而本类的断言正好要看"没人表过态的卡仍是 PENDING"。
 *
 * <p><b>留给第二部分的那几件</b>（本轮不做，件已按可直接复用的形状摆好）：派发补充 §4 的六笔真库账
 * （越权 UPDATE 零行、{@code uk_tool_call} 二次插入、{@code decide} 的事务回滚、
 * {@code selectByToolCallId} 两个 {@code @Param} 落列、跨租户撞号、到期两条查询与 {@code DATETIME(3)}）
 * 与 §4 第 6 条的多卡测量。可复用的口子：{@link #seedAgent(long, Integer)}（要"别人的档案"就用另一个
 * userId 再种一行）、{@link #seedScene(long, Integer)}（要"别人的会话与卡"就再种一套）、
 * {@link #park(Scene, String, Map)}（换成那个人的 {@link Scene} 就在他的会话上真挂起）、
 * {@link #personaColumns(long)} 与 {@link #ledgerStatus(long)}（裸 JDBC 读，不经实体缓存）。
 * 事务回滚那一条不需要把 {@link MessageWriter} 换成替身：恢复任务入队之后、改卡之前把这条会话的
 * <b>会话文档</b>从一次性库里删掉，{@code MessageWriter#updateAndPublish} 就会在真库上抛
 * {@code IllegalStateException}（它先读会话取 userId），而 {@code readCard} 只看消息 id 所以认领前
 * 一路放行——那正是"改卡失败要带着认领与入队一起回滚"的现场。多卡测量的入口是
 * {@link ScriptedModels} 的脚本在第 1 次回两份 {@code agent_update_persona} 提议（两个不同 id）。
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
class PersonaConfirmLiveTest {

    /** 一次性 Mongo 库名：与类上那条覆盖里的路径段是同一个常量，用完 {@code dropDatabase()} 收干净。 */
    static final String THROWAWAY_DATABASE = "cue_probe_t11";

    /** 种下去的档案与会话都归在这个合成用户名下：一个不存在的号，残行既显示不到端上，也推不到任何人。 */
    private static final long SEED_USER_ID = 9_011_001L;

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
    void seedAgentAndConversation() {
        // 第一次写之前先认库名：覆盖失效时这条会在写之前红，而不是把探针写进开发者的 cue 库
        assertThat(messageWriter.database().getName())
            .as("本类的写入必须落在一次性库：spring.mongodb.uri 那条覆盖失效了（改名/被删/被压住），"
                + "再往下写就是动开发者正在用的库")
            .isEqualTo(THROWAWAY_DATABASE);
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
        // content 是入参的 JSON 文本：框架执行工具前校验的是它，不是 input（ToolExecutor.java:204）
        ToolUseBlock toolUse = ToolUseBlock.builder().id(callId).name(AgentPermissions.PERSONA_TOOL)
            .input(args).content(JSONUtil.toJsonStr(args)).build();
        return ChatResponse.builder().id("r-" + callId)
            .content(List.of(toolUse)).finishReason("tool_calls").build();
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
     * 删净本类种的每一行：Mongo 按记下的会话 id 删（消息 + 会话文档），MySQL 按记下的 id 精确物理删，
     * 状态表按 {@code userId:会话 id} 那一格删。断言失败也照跑，所以放在 {@code @AfterEach}。
     * 真被打断没删成也不影响开发者的库：一次性容器 {@code docker rm -f} 就没了，
     * Mongo 那几行在 {@value #THROWAWAY_DATABASE} 里，{@code dropDatabase()} 一起收。
     */
    @AfterEach
    void cleanUp() throws SQLException {
        for (ObjectId id : seededConversations) {
            messageWriter.messages().deleteMany(new Document("conversationId", id));
            messageWriter.conversations().deleteOne(eq("_id", id));
        }
        seededConversations.clear();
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
