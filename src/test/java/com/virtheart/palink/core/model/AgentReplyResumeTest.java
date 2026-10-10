package com.virtheart.palink.core.model;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.virtheart.palink.core.agent.AgentPermissions;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.agent.ConfirmStates;
import com.virtheart.palink.core.agent.SandboxToolFactory;
import com.virtheart.palink.core.agent.TaskQueue;
import com.virtheart.palink.core.agent.TaskTrigger;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.ModelConfig;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 恢复那一轮（Task 9）：用户表态之后，第二次 {@code call()} 把挂起的调用跑完。
 *
 * <p><b>跨任务的那条主线在这里第一次合起来</b>：同一个 spy {@code AgentStateStore} 喂给两个先后任务
 * （生产里是 {@code AgentStateStoreConfig} 那个单例）。第一个普通回合让框架把
 * {@code agent_update_persona} 停在 ASKING 上并把状态写进这个 store；紧接着一个
 * {@code triggerType=CONFIRM} 的任务从<b>同一个 store</b> 读回那份状态，把确认元数据递回去。
 * 两半各自用内存实现都测不出"跨任务"这件事，所以这里不发第二个 store。
 *
 * <p>走的也是<b>真框架</b>：脚本模型只负责发那一次提议，park、把 ASKING 态落进 store、
 * 第二次 {@code call()} 里按 {@code ToolUseBlock.id} 配对、放行之后真的执行工具、
 * 拒绝之后真的不执行并让 Agent 补一句解释，全部由 {@code ReActAgent} 与 {@code PermissionEngine}
 * 自己完成。{@code ConfirmService} 同样是真件（只桩掉它的 mapper 与消息写入）：
 * 账本里那串 {@code proposed} 由第一次挂起时的 {@code openCard} 亲手写下，恢复时由
 * {@code resumeInput} 亲手读回，两端的编码在同一份文件里对接一次。
 * 两边都换成假对象互递消息的话，配对不上、字段丢失这类事一条也看不见。
 *
 * <p>钉住的几件事（对应派发清单）：
 * <ol>
 *   <li>同意 ⇒ 确认元数据交回框架、工具真被执行、正文写回会话（spec §4.3 第一行）。</li>
 *   <li>拒绝 ⇒ 递回的是 {@code confirmed=false}、工具一次都不执行、而 Agent 那句解释照写
 *       （spec §4.3 第二行；addenda §1 明说这一句要保留）。</li>
 *   <li>只有 ALLOWED 算点头：账面以外的状态一律按"没同意"递回框架。
 *       <b>关于"作废"</b>：Task 8 的裁定是认领失败就不入队，所以 {@code resume()} 见不到 EXPIRED，
 *       addenda §1 因此撤掉了 spec 要求的 {@code StopWhenAllDenied} 中间件、也撤掉了 EXPIRED 分支。
 *       "作废不入队、不跑模型"那条路归 Task 10（入队前作废 + 回收器），不在本文件里假装存在。</li>
 *   <li>恢复回合读的是注入的那个 store（{@code getVersioned} 每回合一次），且不读 Mongo 历史。</li>
 *   <li>清状态槽只发生在普通回合（两个回合合起来 {@code delete} 恰好一次）。</li>
 *   <li>恢复回合里第二次提议的卡片旧值来自重读（Task 6 写在 {@code @param agent} 上的验收条件）。</li>
 *   <li>账本行不见了就说清是哪一条，人与 id 两个坐标都给出来。</li>
 * </ol>
 *
 * <p>模型全部是脚本化的假实现（经 Mockito 的 ModelCatalog/ModelFactory 组装进 ModelRouter），
 * 一个字节都不出网；store 用内存实现，不起 Spring、不碰真库。
 */
class AgentReplyResumeTest {

    /** 形如 ObjectId 的会话 id：run() 会拿它建 ObjectId 查历史，短串会先炸在参数上。 */
    private static final String CONVERSATION = "6712a3b4c5d6e7f8a9b0c1d2";

    /** 第一次挂起的那次调用 id：账本、store、恢复信封三处都靠它配对。 */
    private static final String CALL_ID = "call-persona";

    /** 恢复回合里模型再提一次时用的调用 id（与第一张卡不是同一次调用）。 */
    private static final String SECOND_CALL_ID = "call-persona-2";

    private MessageWriter messageWriter;

    private AgentMapper agentMapper;

    private ModelCatalog catalog;

    private ModelFactory modelFactory;

    private CallLogWriter callLogWriter;

    private SandboxLifecycle lifecycle;

    private TaskQueue taskQueue;

    /** 账本：插行由第一次挂起时的 {@code openCard} 真走一次，读行由恢复回合真走一次。 */
    private PendingConfirmMapper pendingMapper;

    private ConfirmService confirmService;

    /** 两个回合共用一个 store —— 这条用例之所以存在的理由（类注释）。 */
    private AgentStateStore store;

    /** 框架与 runner 的日志收进内存，裸跑输出保持干净（同 {@code AgentReplyServiceTest} 的做法）。 */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private Logger coreLogger;

    private Logger runnerLogger;

    @BeforeEach
    void setUp() {
        logs.start();
        coreLogger = (Logger) LoggerFactory.getLogger("io.agentscope.core");
        coreLogger.addAppender(logs);
        coreLogger.setAdditive(false);
        runnerLogger = (Logger) LoggerFactory.getLogger(AgentReplyService.class);
        runnerLogger.addAppender(logs);
        runnerLogger.setAdditive(false);

        messageWriter = mock(MessageWriter.class);
        agentMapper = mock(AgentMapper.class);
        catalog = mock(ModelCatalog.class);
        modelFactory = mock(ModelFactory.class);
        callLogWriter = mock(CallLogWriter.class);
        lifecycle = mock(SandboxLifecycle.class);
        taskQueue = mock(TaskQueue.class);
        pendingMapper = mock(PendingConfirmMapper.class);
        // 真 ConfirmService：resumeInput 是本任务的被测件之一，而它读的 proposed 正是 openCard 写的。
        // 套一层 spy 只为看得到 runner 把哪一份档案交给了卡片、把哪个确认位交给了 resumeInput，
        // 方法体仍然真跑。
        confirmService = spy(new ConfirmService(pendingMapper, messageWriter, taskQueue));
        store = spy(new InMemoryAgentStateStore());

        ModelConfig row = new ModelConfig();
        row.setId(1L);
        row.setModelCode("scripted-model");
        row.setMaxConcurrency(1);
        when(catalog.candidates()).thenReturn(List.of(new ModelCatalog.Callable(row, "test-key")));
        when(catalog.occupy(any())).thenReturn(new ModelCatalog.Slot(new Semaphore(1), 1));
        // 卡片消息落成的样子：openCard 要用返回的 _id 回填账本
        when(messageWriter.append(any(), any(), any(), any(), any(), any()))
            .thenAnswer(invocation -> new Document("_id", new ObjectId()).append("seq", 5L));
        // 挂起的一轮没用到沙盒（工具在权限门之前就停了），finally 于是无事可做
        when(lifecycle.currentFor(3L)).thenReturn(null);
    }

    @AfterEach
    void tearDown() {
        coreLogger.detachAppender(logs);
        coreLogger.setAdditive(true);
        runnerLogger.detachAppender(logs);
        runnerLogger.setAdditive(true);
        logs.stop();
    }

    /**
     * @return 装上共用 store 与真 ConfirmService 的 runner
     */
    private AgentReplyService service() {
        return new AgentReplyService(messageWriter, agentMapper, catalog, modelFactory, callLogWriter,
            new SandboxToolFactory(lifecycle, agentMapper), lifecycle, store, confirmService, pendingMapper);
    }

    /**
     * @param age 档案此刻的年纪；恢复回合靠"返回值一份比一份新"表示库里那一行已经前进
     * @return 一行档案
     */
    private static Agent agent(Integer age) {
        Agent agent = new Agent();
        agent.setId(3L);
        agent.setUserId(1L);
        agent.setName("小助");
        agent.setSystemPrompt("你是个爱动手的智能体。");
        agent.setGender("FEMALE");
        agent.setAge(age);
        return agent;
    }

    /**
     * @return 普通回合的任务行
     */
    private static AgentTask turnTask() {
        AgentTask task = new AgentTask();
        task.setId(7L);
        task.setAgentId(3L);
        task.setUserId(1L);
        task.setConversationId(CONVERSATION);
        task.setTriggerType(TaskTrigger.USER);
        return task;
    }

    /**
     * @param pendingId 挂住的那条账本 id
     * @return {@code TaskQueue#enqueueConfirm} 排出来的那种 CONFIRM 任务行
     */
    private static AgentTask confirmTask(Long pendingId) {
        AgentTask task = turnTask();
        task.setId(8L);
        task.setTriggerType(TaskTrigger.CONFIRM);
        task.setPendingConfirmId(pendingId);
        task.setSeq(5L);
        return task;
    }

    /** 历史里一条用户消息——触发第一个回合的就是它。 */
    private void stubHistory() {
        @SuppressWarnings("unchecked")
        MongoCollection<Document> collection = mock(MongoCollection.class);
        @SuppressWarnings("unchecked")
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(messageWriter.messages()).thenReturn(collection);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Bson.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        doAnswer(invocation -> {
            List<Document> target = invocation.getArgument(0);
            target.addAll(List.of(new Document("senderType", "USER").append("type", "TEXT")
                .append("seq", 1L).append("content", "把你改成 26 岁")));
            return target;
        }).when(iterable).into(any());
    }

    /** 每次被调用都回一份固定脚本的假模型；顺带记下每一轮看到的上下文。 */
    private static final class ScriptedModel implements Model {

        private final Function<Integer, ChatResponse> script;

        final List<List<Msg>> rounds = new ArrayList<>();

        ScriptedModel(Function<Integer, ChatResponse> script) {
            this.script = script;
        }

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            rounds.add(List.copyOf(messages));
            return Flux.just(script.apply(rounds.size()));
        }

        @Override
        public String getModelName() {
            return "scripted";
        }
    }

    /**
     * @param callId 这次调用的 id
     * @param args   提议的参数
     * @return 一次 {@code agent_update_persona} 提议（框架会把它 park 住，工具方法体一次都不进）
     */
    private static ChatResponse proposal(String callId, Map<String, Object> args) {
        // content 是入参的 JSON 文本：框架执行工具前校验的是它，不是 input（ToolExecutor.java:204）
        ContentBlock toolUse = ToolUseBlock.builder().id(callId).name(AgentPermissions.PERSONA_TOOL)
            .input(args).content(JSONUtil.toJsonStr(args)).build();
        return ChatResponse.builder().id("r-" + callId)
            .content(List.of(toolUse)).finishReason("tool_calls").build();
    }

    /**
     * @param text 本轮的定稿正文
     * @return 一句正文（脚本模型不再提任何工具）
     */
    private static ChatResponse text(String text) {
        return ChatResponse.builder().id("r-text")
            .content(List.of(TextBlock.builder().text(text).build()))
            .finishReason("stop").build();
    }

    /**
     * 跑一个普通回合，让框架把那次 {@code agent_update_persona} 提议停在 ASKING 上。
     *
     * <p>顺带把框架那一半钉住：挂起态确实落在<b>注入的那个 store</b> 里，
     * 而落进去的那份上下文带着一条 {@code state=ASKING} 的调用——恢复回合读的就是这一格，
     * 这里不钉，等恢复路径出错已经隔了六个任务。
     *
     * <p>调用方需要先把 {@code agentMapper.selectOne} 桩好：一次挂起会读两次档案
     * （{@code run()} 开头一次、发卡片前重读一次）。
     *
     * @return {@code openCard} 真插进账本的那一行（id 已就地补成 11L，状态仍是 PENDING）
     */
    private PendingConfirm parkOneCall() {
        stubHistory();
        when(modelFactory.create(any()))
            .thenReturn(new ScriptedModel(n -> proposal(CALL_ID, Map.of("age", 26))));

        service().run(turnTask());

        // 挂起的一轮：卡片交出去了，正文没写，工具没跑
        ArgumentCaptor<PendingConfirm> inserted = ArgumentCaptor.forClass(PendingConfirm.class);
        verify(pendingMapper).insert(inserted.capture());
        verify(messageWriter, never()).append(eq(CONVERSATION), eq("AGENT"), eq(3L), eq("TEXT"), any(), any());
        verify(agentMapper, never()).update(any(Agent.class), any());
        PendingConfirm row = inserted.getValue();
        row.setId(11L);
        assertThat(row.getStatus()).isEqualTo(ConfirmStates.PENDING);
        assertThat(row.getToolCallId()).isEqualTo(CALL_ID);
        assertThat(row.getProposed()).contains(CALL_ID).contains(AgentPermissions.PERSONA_TOOL);

        // 框架把挂起态写进注入的这一个 store（键是 "1" + 会话 id），那份状态里有一条 ASKING 的调用
        ArgumentCaptor<State> saved = ArgumentCaptor.forClass(State.class);
        verify(store).saveIfVersion(eq("1"), eq(CONVERSATION), eq("agent_state"), saved.capture(), anyLong());
        assertThat(((AgentState) saved.getValue()).getContext())
            .anySatisfy(msg -> assertThat(msg.getContentBlocks(ToolUseBlock.class))
                .anySatisfy(block -> {
                    assertThat(block.getId()).isEqualTo(CALL_ID);
                    assertThat(block.getState()).isEqualTo(ToolCallState.ASKING);
                }));
        return row;
    }

    /**
     * 把账本改成用户表过态的样子，然后跑恢复回合。
     *
     * @param row    {@link #parkOneCall()} 拿回来的账本行
     * @param status 表态后的状态，见 {@link ConfirmStates}
     * @param resume 恢复回合的脚本模型
     */
    private void runResume(PendingConfirm row, String status, ScriptedModel resume) {
        row.setStatus(status);
        when(pendingMapper.selectOne(any())).thenReturn(row);
        when(modelFactory.create(any())).thenReturn(resume);

        service().run(confirmTask(row.getId()));
    }

    @Test
    void CONFIRM任务把确认元数据交回去并写下恢复后的正文() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        PendingConfirm row = parkOneCall();
        when(agentMapper.update(any(Agent.class), any())).thenReturn(1);
        ScriptedModel resume = new ScriptedModel(n -> text("改好了，我 26 岁"));

        runResume(row, ConfirmStates.ALLOWED, resume);

        // 确认位：ALLOWED ⇒ true。resumeInput 的返回就是递给 call() 的那条 Msg，
        // 所以这里既钉"runner 交了哪个位"，也钉那条 Msg 里配对用的调用 id。
        // 信封的完整形状（name/input/content）由 恢复信封带的是被挂起那次调用的完整形状 那条钉。
        verify(confirmService).resumeInput(same(row), eq(true));
        ConfirmResult sent = firstConfirmResult(confirmService.resumeInput(row, true));
        assertThat(sent.isConfirmed()).isTrue();
        assertThat(sent.getToolCall().getId()).isEqualTo(CALL_ID);

        // 框架按 id 配对上之后真的执行了工具：写的是被点头那份参数，归属仍是构造里绑定的 context
        ArgumentCaptor<Agent> patch = ArgumentCaptor.forClass(Agent.class);
        verify(agentMapper).update(patch.capture(), any());
        assertThat(patch.getValue().getAge()).isEqualTo(26);
        assertThat(patch.getValue().getId()).isEqualTo(3L);
        assertThat(patch.getValue().getUserId()).isEqualTo(1L);
        // 工具跑完 Agent 接着推理，那句定稿就是本轮产出，写回同一个会话——只此一条
        verify(messageWriter).append(CONVERSATION, "AGENT", 3L, "TEXT", "改好了，我 26 岁", "FINAL");

        // 清状态槽只发生在普通回合：两个回合合起来恰好一次。恢复回合清了就没有 ASKING 态可配对，
        // 用户点的那次同意会永远送不回去（Task 3 的裁定）。
        verify(store, times(1)).delete("1", CONVERSATION);
        // 恢复回合读的还是这一个 store：每回合一次读，两个回合两次
        verify(store, times(2)).getVersioned(eq("1"), eq(CONVERSATION), eq("agent_state"), eq(AgentState.class));
        // 恢复回合沿用库里那份权限表（派发补充 §4 要核的事）：把这一回合落库的状态抓出来按值比，
        // 现实是全等仍然成立——框架在这条路上没有给持久 context 追加过规则（没 enrich）：唯一的加规则
        // 点在 ReActAgent.java:1978-1982，它只在 ConfirmResult.getRules() 非空时才
        // permissionEngine.addRule(...)，而我们用的是两参构造（ConfirmResult.java:48-50，rules=null，
        // 产品上没有"以后都允许"这个选项）。于是 AgentReplyServiceTest 里那条 isEqualTo(forTask())
        // 的全等断言不用改成子集，"全等"这件事在普通回合与恢复回合都还钉着。
        ArgumentCaptor<State> resumed = ArgumentCaptor.forClass(State.class);
        verify(store, times(2)).saveIfVersion(eq("1"), eq(CONVERSATION), eq("agent_state"),
            resumed.capture(), anyLong());
        assertThat(((AgentState) resumed.getAllValues().get(1)).getPermissionContext())
            .isEqualTo(AgentPermissions.forTask());
        // 恢复回合不读 Mongo 历史：这一轮的输入只有那条确认信封（Task 3 裁定"只带 ConfirmResult 那一条"）
        verify(messageWriter, times(1)).messages();
        // 恢复轮只跑 agent_update_persona，一个沙盒都不该起（spec §3.4）
        verify(lifecycle, never()).acquire(anyLong(), anyLong(), anyLong());
    }

    /**
     * 只有 ALLOWED 算点头。
     *
     * <p>真跑起来 {@code resume()} 见不到 EXPIRED（Task 8：认领失败就不入队；addenda §1 因此撤了
     * EXPIRED 分支与那个中间件），这条种的是账面以外的状态，钉的是判据本身：
     * 写成"不是 DENIED 就算同意"时，这张没人表过态的卡会被当成同意放行——
     * 而只看 ALLOWED/DENIED 两种行是测不出差别的（那两个值在两种写法下结果相同）。
     */
    @Test
    void 没落在ALLOWED上的状态一律按没同意递回框架() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        PendingConfirm row = parkOneCall();
        when(agentMapper.update(any(Agent.class), any())).thenReturn(1);

        runResume(row, ConfirmStates.EXPIRED, new ScriptedModel(n -> text("这张卡过期了，我先不动你的设定")));

        verify(confirmService).resumeInput(same(row), eq(false));
        assertThat(firstConfirmResult(confirmService.resumeInput(row, false)).isConfirmed()).isFalse();
        verify(agentMapper, never()).update(any(Agent.class), any());
    }

    /**
     * 拒绝这一条的三面镜子（spec §4.3 第二行 + addenda §1）：递给框架的确认位是 false、
     * 工具方法体一次都不进、而 Agent 那句解释照旧写回会话。
     *
     * <p>名字里的"递成"而不是派发清单上的 {@code confirmed=false}：Java 标识符不许有 {@code =}，
     * 那个名字编译不过（本轮实测报"需要'('"）。
     */
    @Test
    void 拒绝时把确认位递成false且工具一次都不执行() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        PendingConfirm row = parkOneCall();
        when(agentMapper.update(any(Agent.class), any())).thenReturn(1);
        ScriptedModel resume = new ScriptedModel(n -> text("好的，那我不改了"));

        runResume(row, ConfirmStates.DENIED, resume);

        // (a) DENIED ⇒ 递回框架的确认位是 false（"别把没点头当成点头"）
        verify(confirmService).resumeInput(same(row), eq(false));
        ConfirmResult sent = firstConfirmResult(confirmService.resumeInput(row, false));
        assertThat(sent.isConfirmed()).isFalse();
        assertThat(sent.getToolCall().getId()).isEqualTo(CALL_ID);
        // (b) 工具方法体一次都没进
        verify(agentMapper, never()).update(any(Agent.class), any());
        // (c) 那句解释就是本轮产出，照常写回（addenda §1：这一句要保留）
        verify(messageWriter).append(CONVERSATION, "AGENT", 3L, "TEXT", "好的，那我不改了", "FINAL");
        // 框架自己往上下文里补了那条 DENIED 工具结果，模型正是看着它说出那句解释的：
        // 它出现在模型输入里，只可能因为我们把 confirmed=false 递了回去
        assertThat(resume.rounds).hasSize(1);
        assertThat(resume.rounds.get(0)).anySatisfy(msg ->
            assertThat(msg.getContentBlocks(ToolResultBlock.class)).anySatisfy(result -> {
                assertThat(result.getId()).isEqualTo(CALL_ID);
                assertThat(result.getState()).isEqualTo(ToolResultState.DENIED);
            }));
    }

    /**
     * 恢复信封带的是被挂起那次调用的完整形状：框架按 id 配对，而执行前用 {@code content} 校验参数
     * （{@code ToolExecutor.java:204}），所以 id、name、input、content 四样一个都不能少。
     *
     * <p>正文那一半也是框架事实，不是猜的：{@code Msg} 的构造允许空正文（{@code Msg.java:149-166}，
     * 校验入口 {@code :166} → {@code validateRoleContent} 在 {@code :182} 遇到空 content 直接 return），
     * 而 HITL 分支压根不把这封信追加进上下文（{@code ReActAgent.java:1753-1757} 只调
     * {@code validateAndAcceptConfirmResults} 与 {@code resumeAgent()}；{@code addToContext} 只在
     * :1747 与 :1766 那两条普通分支上）。于是这里<b>不需要占位正文</b>：
     * 这条不是给人看的消息，是配对用的信封，塞一句假话反而会被模型当成人说的话。
     */
    @Test
    void 恢复信封带的是被挂起那次调用的完整形状() {
        PendingConfirm row = new PendingConfirm();
        row.setId(11L);
        row.setUserId(1L);
        row.setToolCallId(CALL_ID);
        row.setProposed(JSONUtil.toJsonStr(new JSONObject()
            .set("id", CALL_ID).set("name", AgentPermissions.PERSONA_TOOL)
            .set("input", Map.of("age", 26))));

        Msg envelope = confirmService.resumeInput(row, true);

        assertThat(envelope.getContent()).as("只有元数据的信封，不占正文").isEmpty();
        ConfirmResult sent = firstConfirmResult(envelope);
        assertThat(sent.isConfirmed()).isTrue();
        assertThat(sent.getToolCall().getId()).isEqualTo(CALL_ID);
        assertThat(sent.getToolCall().getName()).isEqualTo(AgentPermissions.PERSONA_TOOL);
        assertThat(sent.getToolCall().getInput()).containsEntry("age", 26);
        assertThat(sent.getToolCall().getContent()).isEqualTo("{\"age\":26}");
    }

    /**
     * 恢复回合里第二次提议：卡片上的旧值取<b>重读</b>后的档案
     * （Task 6 写在 {@code ConfirmService#openCard} 的 {@code @param agent} 上的验收条件）。
     *
     * <p>时序：批准 ⇒ {@code PersonaTools} 真写了库（age 由 null 变 26）⇒ 模型再提一次 ⇒
     * {@code handleAsking} 若还用 {@code run()} 开头那份快照，卡片就会把旧值写成 null，
     * 让用户去点头一件已经改掉的事。档案行是 mock 的，这里用连续的返回值表示"库里那一行前进了"：
     * 前三次是 null（第一个回合读两次、恢复回合开头读一次），第四次才是写后的 26。
     */
    @Test
    void 恢复回合的第二次提议用重读后的档案发卡片() {
        Agent stale = agent(null);
        Agent fresh = agent(26);
        when(agentMapper.selectOne(any())).thenReturn(stale, stale, stale, fresh);
        PendingConfirm row = parkOneCall();
        when(agentMapper.update(any(Agent.class), any())).thenReturn(1);
        // 恢复回合：工具跑完之后模型再提一次，那一次同样被 park 住
        ScriptedModel resume = new ScriptedModel(n -> proposal(SECOND_CALL_ID, Map.of("age", 27)));

        runResume(row, ConfirmStates.ALLOWED, resume);

        ArgumentCaptor<Agent> cards = ArgumentCaptor.forClass(Agent.class);
        verify(confirmService, times(2)).openCard(any(), cards.capture(), any(ToolUseBlock.class));
        assertThat(cards.getAllValues().get(0).getAge()).as("第一张卡：库还没被写过").isNull();
        assertThat(cards.getAllValues().get(1).getAge()).as("第二张卡：旧值要取写后的那一份").isEqualTo(26);
        assertThat(cards.getAllValues().get(1).getId()).isEqualTo(3L);
        // 第二张卡指着第二次调用，不是把第一张重发一遍
        ArgumentCaptor<ToolUseBlock> asked = ArgumentCaptor.forClass(ToolUseBlock.class);
        verify(confirmService, times(2)).openCard(any(), any(), asked.capture());
        assertThat(asked.getAllValues().get(1).getId()).isEqualTo(SECOND_CALL_ID);
        // 又挂起了，这一轮照样不写正文
        verify(messageWriter, never()).append(eq(CONVERSATION), eq("AGENT"), eq(3L), eq("TEXT"), any(), any());
    }

    /**
     * 重读读不到档案（行被删了）时退回手上那一份，并在日志里说清——
     * 卡片已经欠着用户，宁可旧值可能过期，也别让"发不出卡"变成一件没人知道的事。
     */
    @Test
    void 重读不到档案时退回手上那份并留下一条警告() {
        Agent snapshot = agent(null);
        // 四次读：①第一个回合 run() ②第一张卡的重读 ③恢复回合 run()（这一份就是"手上那份"）
        // ④第二张卡的重读——库里那一行已经不见了
        when(agentMapper.selectOne(any())).thenReturn(agent(null), agent(null), snapshot, (Agent) null);
        PendingConfirm row = parkOneCall();
        when(agentMapper.update(any(Agent.class), any())).thenReturn(1);
        ScriptedModel resume = new ScriptedModel(n -> proposal(SECOND_CALL_ID, Map.of("age", 27)));

        runResume(row, ConfirmStates.ALLOWED, resume);

        ArgumentCaptor<Agent> cards = ArgumentCaptor.forClass(Agent.class);
        verify(confirmService, times(2)).openCard(any(), cards.capture(), any(ToolUseBlock.class));
        assertThat(cards.getAllValues().get(0)).isNotSameAs(snapshot);
        assertThat(cards.getAllValues().get(1)).isSameAs(snapshot);
        assertThat(logs.list).filteredOn(event -> event.getLevel() == Level.WARN)
            .anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("卡片沿用本轮开头的档案").contains("3"));
    }

    @Test
    void 账本行不见了时说清是哪一条不见了() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        when(pendingMapper.selectOne(any())).thenReturn(null);

        assertThatThrownBy(() -> service().run(confirmTask(11L)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("要恢复的确认请求不见了")
            .hasMessageContaining("11")
            .hasMessageContaining("1");

        // 还没进 drive：一次模型都没调，没有沙盒可停，更没有清状态槽
        verify(modelFactory, never()).create(any());
        verify(store, never()).delete(any(), any());
        verify(confirmService, never()).resumeInput(any(), anyBoolean());
    }

    /**
     * 那一行属于别人时同样按"不见了"说（派发补充 §5 只要一条异常分支，不分成两种文案）。
     *
     * <p>SQL 里那个 {@code user_id} 条件才是真库那道边界，而它在这一层钉不住
     * （MyBatis-Plus 延迟绑定，删掉它整套单测照样绿——Task 5 与 Task 8 撞的是同一面墙，归 Task 11）。
     * 这里钉的是 Java 侧那一次再比：桩把"别人的那一行"递过来时必须停下。
     * 不停下的代价不是读到别人的旧值那么简单——{@code pendingConfirmId} 一旦被写错，
     * 这条恢复任务会拿着<b>别人</b>那次挂起的调用（工具名、参数都在 proposed 里）在<b>自己</b>的会话上跑。
     */
    @Test
    void 账本行不属于这个人时也说成不见了() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        PendingConfirm someoneElse = new PendingConfirm();
        someoneElse.setId(11L);
        someoneElse.setUserId(99L);
        someoneElse.setConversationId("6712a3b4c5d6e7f8a9b0c1d3");
        someoneElse.setToolCallId(CALL_ID);
        someoneElse.setToolName(AgentPermissions.PERSONA_TOOL);
        someoneElse.setStatus(ConfirmStates.ALLOWED);
        someoneElse.setProposed(JSONUtil.toJsonStr(new JSONObject()
            .set("id", CALL_ID).set("name", AgentPermissions.PERSONA_TOOL)
            .set("input", Map.of("age", 26))));
        when(pendingMapper.selectOne(any())).thenReturn(someoneElse);

        assertThatThrownBy(() -> service().run(confirmTask(11L)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("要恢复的确认请求不见了")
            .hasMessageContaining("11");

        // 一句确认都没递出去，一轮模型都没起
        verify(confirmService, never()).resumeInput(any(), anyBoolean());
        verify(modelFactory, never()).create(any());
    }

    /**
     * 取出那条信封里递给框架的第一次表态。
     *
     * @param envelope {@code ConfirmService#resumeInput} 的返回值
     * @return 第一条 {@link ConfirmResult}
     */
    @SuppressWarnings("unchecked")
    private static ConfirmResult firstConfirmResult(Msg envelope) {
        List<ConfirmResult> raw = (List<ConfirmResult>) envelope.getMetadata().get(Msg.METADATA_CONFIRM_RESULTS);
        assertThat(raw).as("信封里没有确认结果").hasSize(1);
        return raw.get(0);
    }
}
