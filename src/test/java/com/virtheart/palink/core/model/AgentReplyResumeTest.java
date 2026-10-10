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
import com.virtheart.palink.core.sandbox.SandboxStates;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.ModelConfig;
import com.virtheart.palink.entity.PendingConfirm;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import io.agentscope.core.event.ConfirmResult;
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

import java.time.LocalDateTime;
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
import static org.mockito.Mockito.clearInvocations;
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
 *       <b>关于"作废"</b>：{@code resume()} 见不到 EXPIRED 这句话<b>是靠别处的行为才成立的</b>——
 *       Task 8 认领失败就不入队，而 Task 10 的 {@code expireStale} <b>不入队</b>（addenda §1 的裁定，
 *       本轮刚把计划与 spec 改成与它一致）；回收器哪天入队，EXPIRED 立刻可达、被撤掉的那个
 *       {@code StopWhenAllDenied} 也就重新有了读者。这里种的是账面以外的状态，钉的是判据本身，
 *       不是在声明"这种状态可达"。</li>
 *   <li>恢复回合读的是注入的那个 store：框架每回合自己读一次，恢复回合另加本层那一次
 *       "挂起的调用还在不在"的前置读（I-2），两个回合合起来三次；且不读 Mongo 历史。</li>
 *   <li>清状态槽只发生在普通回合（两个回合合起来 {@code delete} 恰好一次）。</li>
 *   <li>恢复回合里第二次提议的卡片旧值来自重读（Task 6 写在 {@code @param agent} 上的验收条件）。</li>
 *   <li>账本行不见了就说清是哪一条，人与 id 两个坐标都给出来。</li>
 *   <li>挂起的调用已经不在这条会话的状态里时响亮地失败，不让模型对着一张没法执行的卡说一句话
 *       （I-2 的两种收场：槽被中间那一轮清空、槽里换成另一条调用；失败点仍在 guard 内，沙盒照旧停）。</li>
 *   <li>一条回合同时挂两张卡、只点其中一张时，重新挂起不再重开已有的那张（I-3 的<b>兜住</b>，
 *       不是终态设计：多卡语义归控制器那条最终复核的决定）。</li>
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

    /**
     * 第二条调用 id：恢复回合里模型再提一次时用它，I-3 那条用例里它也当"同一轮里另一张还挂着的
     * 兄弟卡"用（两处要的不是同一次调用，与 {@link #CALL_ID} 都不是）。
     */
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

    /** 框架、runner 与账本（ConfirmService）的日志收进内存，裸跑输出保持干净（同 {@code AgentReplyServiceTest} 的做法）。 */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private Logger coreLogger;

    private Logger runnerLogger;

    private Logger confirmLogger;

    @BeforeEach
    void setUp() {
        logs.start();
        coreLogger = (Logger) LoggerFactory.getLogger("io.agentscope.core");
        coreLogger.addAppender(logs);
        coreLogger.setAdditive(false);
        runnerLogger = (Logger) LoggerFactory.getLogger(AgentReplyService.class);
        runnerLogger.addAppender(logs);
        runnerLogger.setAdditive(false);
        // 卡片复用那一步要说得出话（I-3 的兜住不能是静默的），所以它的 logger 也收进来
        confirmLogger = (Logger) LoggerFactory.getLogger(ConfirmService.class);
        confirmLogger.addAppender(logs);
        confirmLogger.setAdditive(false);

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
        confirmLogger.detachAppender(logs);
        confirmLogger.setAdditive(true);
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
     * @return 一个"这一轮确实起过沙盒"的账本行；用在 guard 里抛出去的那条路径上，
     *         证明 {@code finally} 照旧按"任务结束即停"以空串停掉它（同 {@code AgentReplyServiceTest} 那条钉子）
     */
    private static Sandbox runningSandbox() {
        Sandbox sandbox = new Sandbox();
        sandbox.setId(9L);
        sandbox.setAgentId(3L);
        sandbox.setState(SandboxStates.RUNNING);
        sandbox.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        return sandbox;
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
     * @return 一次 {@code agent_update_persona} 提议的调用块
     */
    private static ToolUseBlock toolUse(String callId, Map<String, Object> args) {
        // content 是入参的 JSON 文本：框架执行工具前校验的是它，不是 input（ToolExecutor.java:204）
        return ToolUseBlock.builder().id(callId).name(AgentPermissions.PERSONA_TOOL)
            .input(args).content(JSONUtil.toJsonStr(args)).build();
    }

    /**
     * @param callId 这次调用的 id
     * @param args   提议的参数
     * @return 一次 {@code agent_update_persona} 提议（框架会把它 park 住，工具方法体一次都不进）
     */
    private static ChatResponse proposal(String callId, Map<String, Object> args) {
        return ChatResponse.builder().id("r-" + callId)
            .content(List.of(toolUse(callId, args))).finishReason("tool_calls").build();
    }

    /**
     * 一条回合同时提议两次调用（模型可以在一个回包里给多个 tool_use）——I-3 那条用例的入口形状。
     *
     * @return 带着两块提议的回包；两块都会被权限门 park 住
     */
    private static ChatResponse twoProposals() {
        return ChatResponse.builder().id("r-two")
            .content(List.of(toolUse(CALL_ID, Map.of("age", 26)), toolUse(SECOND_CALL_ID, Map.of("age", 27))))
            .finishReason("tool_calls").build();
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
     * 跑一个普通回合，让<b>两条</b> {@code agent_update_persona} 提议一起停在 ASKING 上（I-3 的入口）。
     *
     * <p>一个回包里给两个 tool_use 是模型合法的输出形状，框架对每一个 ASKING 块都开一张卡
     * （{@code AgentReplyService.handleAsking}），于是账本两行、卡片两条，都指向同一个挂起状态槽。
     *
     * @return {@code openCard} 真插进账本的那两行（id 就地补成 11L / 12L，状态仍是 PENDING）
     */
    private List<PendingConfirm> parkTwoCalls() {
        stubHistory();
        when(modelFactory.create(any())).thenReturn(new ScriptedModel(n -> twoProposals()));

        service().run(turnTask());

        ArgumentCaptor<PendingConfirm> inserted = ArgumentCaptor.forClass(PendingConfirm.class);
        verify(pendingMapper, times(2)).insert(inserted.capture());
        verify(messageWriter, times(2)).append(eq(CONVERSATION), eq("AGENT"), eq(3L),
            eq("AUTHORIZATION"), any(), any());
        verify(messageWriter, never()).append(eq(CONVERSATION), eq("AGENT"), eq(3L), eq("TEXT"), any(), any());
        verify(agentMapper, never()).update(any(Agent.class), any());
        List<PendingConfirm> rows = inserted.getAllValues();
        assertThat(rows).extracting(PendingConfirm::getToolCallId)
            .containsExactlyInAnyOrder(CALL_ID, SECOND_CALL_ID);
        // id 空间由数据库自增给：桩不会填，恢复回合与卡片复用都靠它
        rows.get(0).setId(11L);
        rows.get(1).setId(12L);
        return rows;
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

        // 确认位：ALLOWED ⇒ true。钉法是"生产实际递出去的那一份"——verify 认的是同一个 row 实例与
        // 那个位，而"真工具真跑了"由下面的 agentMapper.update 认，信封形状（id/name/input/content）
        // 由 恢复信封带的是被挂起那次调用的完整形状 认。这里不再自己调一次 resumeInput 去检查返回值：
        // 那拿到的是新造的对象，不是递给框架的那份，三套机制里它是最弱的一套。
        verify(confirmService).resumeInput(same(row), eq(true));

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
        // 恢复回合读的还是这一个 store：框架每回合自己读一次（activateSlotForContext），
        // 恢复回合另加本层那一次前置检查（requireAskingCallStillPending 沿的是同一个公开口子、
        // 同一组坐标），所以两个回合合起来三次。钉的是"读的都注入的这一个 store、都落在这一格"，
        // 不是次数本身——次数变了要说清是谁读的。
        verify(store, times(3)).getVersioned(eq("1"), eq(CONVERSATION), eq("agent_state"), eq(AgentState.class));
        // 恢复回合沿用库里那份权限表（派发补充 §4 要核的事）：把这一回合落库的状态抓出来按值比，
        // 现实是全等仍然成立——框架在这条路上没有给持久 context 追加过规则（没 enrich）：唯一的加规则
        // 点在 ReActAgent.java:1976-1984，它只在 ConfirmResult.getRules() 非空时才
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
     * <p>这条种的是账面以外的状态（EXPIRED），钉的是判据本身：写成"不是 DENIED 就算同意"时，
     * 这张没人表过态的卡会被当成同意放行——而只看 ALLOWED/DENIED 两种行测不出差别
     * （那两个值在两种写法下结果相同，Task 9 报告 §7a 记的就是这个算术）。
     *
     * <p>它在生产里今天走不到，而<b>这句只靠一件别处的行为撑着</b>：Task 10 的 {@code expireStale}
     * 不入队（addenda §1 的裁定；回收器若入队，这条立刻可达、那个被撤掉的中间件也就重新有了读者）。
     * 所以这里种的是一个<b>不该由 {@code resume()} 收到</b>的状态，不是在声明它能被收到。
     * 真收到了也没有第二条路：这一条用例演的是"照样按没同意交给框架走完"，
     * 挂起态是否还在由本层那句前置检查兜（{@code AgentReplyService#requireAskingCallStillPending}）。
     */
    @Test
    void 没落在ALLOWED上的状态一律按没同意递回框架() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        PendingConfirm row = parkOneCall();
        when(agentMapper.update(any(Agent.class), any())).thenReturn(1);

        runResume(row, ConfirmStates.EXPIRED, new ScriptedModel(n -> text("这张卡过期了，我先不动你的设定")));

        // 只钉"生产实际递出去的那一份"：同一个 row 实例 + 确认位 false（信封形状另有一条用例钉）
        verify(confirmService).resumeInput(same(row), eq(false));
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

        // (a) DENIED ⇒ 递回框架的确认位是 false（"别把没点头当成点头"）——认的是生产实际递出去的那一份，
        // 不再自己调一次 resumeInput 检查返回值（那是新造的对象；形状另有 恢复信封… 那条钉）
        verify(confirmService).resumeInput(same(row), eq(false));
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
     * <p>正文那一半也是框架事实，不是猜的：{@code Msg} 的构造允许空正文（{@code Msg.java:149-153}
     * 把 null 折成空表，校验入口 {@code :166} → {@code validateRoleContent} 在 {@code :181-183}
     * 遇到空 content 直接 return），
     * 而 HITL 分支压根不把这封信追加进上下文（{@code ReActAgent.java:1751-1757} 只调
     * {@code validateAndAcceptConfirmResults} 与 {@code resumeAgent()}；{@code addToContext} 只在
     * :1747 与 :1766 那两条普通分支上）。于是这里<b>不需要占位正文</b>：
     * 这条不是给人看的消息，是配对用的信封，塞一句假话反而会被模型当成人说的话。
     *
     * <p>这一条同时是"信封形状"唯一的钉子：另外两条用例里那两次 {@code resumeInput} 的直接再调用
     * 拿到的是<b>新造的对象</b>、不是生产递给框架的那一份，已经删掉；"runner 交的是哪一份"由
     * {@code verify(confirmService).resumeInput(same(row), eq(…))} 与"工具真跑了／真没跑"共同钉。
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
     * 挂起态已经不在了，恢复要响亮地失败，而不是让模型对着一张没法执行的卡说一句话（I-2）。
     *
     * <p>跑的是真实存在的那条时序（Task 9 报告 §3 探针 A 记的就是它）：卡片还挂着 PENDING ⇒ 用户先发了
     * 一条新消息 ⇒ 那个普通回合按 Task 3 的裁定清了状态槽（挂起的调用随之失效）⇒ 他再来点那张没作废的卡
     * ⇒ {@code decide} 只认账本状态，认领得到 PENDING 行、CONFIRM 任务照旧入队。没有这道检查时框架走
     * 普通分支（{@code ReActAgent.java:1743-1749}），把那封只有元数据的信封当成一条<b>空正文的 USER 消息</b>
     * 追加进上下文再问模型：被批准的调用一次都没跑，会话里多一句用户没要的回复，账本还写着 ALLOWED——
     * 三个信号全是静默的。现在任务落 FAILED，日志自己说清为什么。
     *
     * <p>为什么这道检查必须在这里，而不能寄望于"入队的人先看过状态"：本层看不到入队那一步，
     * 而 {@code TaskTrigger.TIMER} / {@code WEBHOOK} 已经声明了却还没有入队点。今天唯一挡着这条路的
     * 是"回收器不入队"（addenda §1 的裁定，它靠 Task 10 的 {@code expireStale} 不调 {@code enqueueConfirm}
     * 才成立）——那是一件别处的行为，不是一条能响的检查。
     *
     * <p>失败点排在 {@code drive} 的 guard <b>之内</b>、{@code call} 之前（Task 3 复核留下的那条要求：
     * 本轮任何会抛的动作都不许绕过"任务边界停沙盒"），所以这条用例同时钉住沙盒照旧以空串停掉。
     */
    @Test
    void 挂起的调用已不在状态里时恢复要响亮地失败而不是出幽灵回复() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        PendingConfirm row = parkOneCall();
        row.setStatus(ConfirmStates.ALLOWED);

        // 用户没点卡片，先发了一条新消息：那个普通回合清了状态槽，也把自己那份状态写了回去
        when(modelFactory.create(any())).thenReturn(new ScriptedModel(n -> text("我先答一句别的")));
        service().run(turnTask());
        verify(messageWriter).append(CONVERSATION, "AGENT", 3L, "TEXT", "我先答一句别的", "FINAL");

        // 他随后点那张还挂在账本上的卡：CONFIRM 任务入队，恢复回合开始
        clearInvocations(modelFactory, messageWriter, lifecycle);
        Sandbox sandbox = runningSandbox();
        when(lifecycle.currentFor(3L)).thenReturn(sandbox);
        when(pendingMapper.selectOne(any())).thenReturn(row);
        // 这句就是"幽灵回复"：跑到模型才看得见，所以它一次都不该被问起
        when(modelFactory.create(any())).thenReturn(new ScriptedModel(n -> text("这句用户没要")));

        assertThatThrownBy(() -> service().run(confirmTask(row.getId())))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("挂起的调用已不在这条会话的状态里")
            .hasMessageContaining(CALL_ID);

        // 框架一次都没被问到：没有第二轮模型，会话里也就没有那句幽灵回复
        verify(modelFactory, never()).create(any());
        verify(messageWriter, never()).append(any(), any(), any(), any(), any(), any());
        // 抛出去的地方仍在 guard 里：沙盒照旧按"任务结束即停"以空串停
        verify(lifecycle).release(sandbox, "");
    }

    /**
     * 状态槽里换成了<b>另一条</b> ASKING 调用时，也要由本层先点名"找而找不到的那一次调用"（I-2 的另一半收场）。
     *
     * <p>Task 9 报告 §3 探针 B 实测的形状：卡片 A 还挂着 ⇒ 用户发新消息 ⇒ 那一轮清了槽、又挂起一张新卡 B
     * ⇒ 他回来点 A。以前框架按 id 配不上对，抛的是
     * {@code ConfirmResult references non-ASKING tool call ID: call-persona. Expected: [call-persona-2]}
     * （{@code ReActAgent.java:1885-1890}）——至少是响的，但那句话报的是"期望哪些 id"，
     * 读的人还得自己反推是那张卡被顶掉了。现在本层在把信封递给框架<b>之前</b>就拦下，说的是要找的那一次
     * 调用不见了。这条用例同时钉住检查认的是 <b>id</b>，不是"槽里随便还有条 ASKING 就行"。
     */
    @Test
    void 状态槽里是另一条挂起的调用时也点名不见的那一条() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        PendingConfirm first = parkOneCall();
        first.setStatus(ConfirmStates.ALLOWED);

        // 中间那个普通回合：清了槽，然后把自己的那次提议（SECOND_CALL_ID）停在 ASKING 上
        when(modelFactory.create(any()))
            .thenReturn(new ScriptedModel(n -> proposal(SECOND_CALL_ID, Map.of("age", 27))));
        service().run(turnTask());
        verify(pendingMapper, times(2)).insert(any(PendingConfirm.class));

        // 用户回来点第一张卡：账本仍是那条 CALL_ID，而槽里的 ASKING 已经是另一条
        clearInvocations(modelFactory);
        when(pendingMapper.selectOne(any())).thenReturn(first);

        assertThatThrownBy(() -> service().run(confirmTask(first.getId())))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("挂起的调用已不在这条会话的状态里")
            .hasMessageContaining(CALL_ID);

        // 拦在递信封之前：恢复回合一次模型都没起（前面那两回是开卡与顶卡那两个普通回合的）
        verify(modelFactory, never()).create(any());
    }

    /**
     * 一条回合同时挂两张卡、用户只点其中一张：这一轮重新停在"等表态"时不许把已经存在的那张卡再开一遍（I-3）。
     *
     * <p>框架事实（按 2.0.3 sources 复核过）：答掉一块之后，{@code applyConfirmResults} 把那块提成
     * {@code ALLOWED}（{@code ReActAgent.java:1976-1984}），而 {@code acting(0)} 的
     * {@code extractPendingToolCalls()} 里仍留着没被应答的那块（{@code :2718}、{@code :3892-3902}）；
     * {@code actingStream} 只在 pending 为空时才 {@code runToolBatch}（{@code :2861-2864}），
     * 于是回合重新停在 {@code PERMISSION_ASKING}，{@code handleAsking} 又把那块兄弟卡交回 {@code openCard}。
     * 不兜住就是：同一个 {@code tool_call_id} 再插一次 ⇒ 撞 {@code uk_tool_call}（V3:30）⇒ 任务 FAILED，
     * 用户这次点下去什么也没留下（再点也被 {@code ConfirmService#decide} 当终态忽略）。
     *
     * <p><b>本轮只做兜住，不是终态设计</b>："答一张卡是否该把整批挂起调用一起答掉"归控制器，
     * 最终复核时定。所以这里同时钉住兜住之后仍然没解决的那一半——已批准那块照样没执行
     * （{@code agentMapper.update} 一次都没发生）：账本写着 ALLOWED 而工具没跑，这条也留给那同一个决定。
     */
    @Test
    void 一条回合挂两张卡时答一张不再重开同一张卡() {
        when(agentMapper.selectOne(any())).thenReturn(agent(null));
        List<PendingConfirm> rows = parkTwoCalls();
        when(agentMapper.update(any(Agent.class), any())).thenReturn(1);
        PendingConfirm answered = rowOf(rows, CALL_ID);
        PendingConfirm sibling = rowOf(rows, SECOND_CALL_ID);
        // 那块兄弟卡在账本里本来就有行（V3:30 的 uk_tool_call 保证同一次调用最多一行），真库上
        // openCard 一问就问得到它。单测层只能把这一问具名地桩出来：递给 selectByToolCallId 的是不是
        // <b>这次挂起那个 block 的 id 加本轮任务的归属人</b>（1L，见 turnTask()），由 ConfirmCardTest 的
        // 复用与撞号两条用例钉；"这两个参数落进 SQL 之后走的确实是 tool_call_id 与 user_id 那两列"
        // 仍是真库那道账（MyBatis-Plus 延迟绑定，Task 5 / 8 / 9 同一面墙）。
        when(pendingMapper.selectByToolCallId(SECOND_CALL_ID, 1L)).thenReturn(sibling);

        runResume(answered, ConfirmStates.ALLOWED, new ScriptedModel(n -> text("这一轮不该被问到")));

        // 账本只两行、卡片只两条：恢复回合重新挂起时既没新增行、也没新增卡
        verify(pendingMapper, times(2)).insert(any(PendingConfirm.class));
        verify(messageWriter, times(2)).append(eq(CONVERSATION), eq("AGENT"), eq(3L),
            eq("AUTHORIZATION"), any(), any());
        // 兜住的收场是"仍等用户表态"：不抛、也不写正文
        verify(messageWriter, never()).append(eq(CONVERSATION), eq("AGENT"), eq(3L), eq("TEXT"), any(), any());
        // 确实用那次挂起的调用 id 问过一句"这张卡开过没有"：第一回合开两张卡各问一句，
        // 恢复回合只对那块兄弟卡再问一句——已经答掉的那块不再回到 openCard
        verify(pendingMapper, times(2)).selectByToolCallId(SECOND_CALL_ID, 1L);
        verify(pendingMapper, times(1)).selectByToolCallId(CALL_ID, 1L);
        // 兜住不能是静默的：日志里要说得出"哪一行已经存在、所以没重开"
        assertThat(logs.list).filteredOn(event -> event.getLevel() == Level.INFO)
            .anySatisfy(event -> assertThat(event.getFormattedMessage())
                .contains("卡片不重开").contains(SECOND_CALL_ID));
        // 兜住没解决的半条（记账给最终复核的那个决定）：已批准那次调用照样没执行
        verify(agentMapper, never()).update(any(Agent.class), any());
    }

    /**
     * @param rows       {@link #parkTwoCalls()} 拿回来的两行
     * @param toolCallId 要哪一次调用的那一行
     * @return 账本里对应那次调用的行
     */
    private static PendingConfirm rowOf(List<PendingConfirm> rows, String toolCallId) {
        return rows.stream().filter(r -> toolCallId.equals(r.getToolCallId())).findFirst().orElseThrow();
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
