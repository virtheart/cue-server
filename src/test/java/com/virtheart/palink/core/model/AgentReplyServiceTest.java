package com.virtheart.palink.core.model;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.virtheart.palink.core.agent.AgentPermissions;
import com.virtheart.palink.core.agent.ConfirmService;
import com.virtheart.palink.core.agent.SandboxToolFactory;
import com.virtheart.palink.core.agent.TaskPoller;
import com.virtheart.palink.core.agent.TaskQueue;
import com.virtheart.palink.core.sandbox.ExecResult;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.core.sandbox.SandboxStates;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.ModelConfig;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.mapper.PendingConfirmMapper;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import reactor.core.publisher.Flux;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务边界那一轮的接线：历史拼装 → 带沙盒工具跑一圈 ReAct → 正文写回会话 → <b>finally 里停沙盒</b>。
 *
 * <p>这几条是 Task 15 的整段契约，逐条钉住：
 * <ol>
 *   <li>模型发起 tool_use 时，工具真的通过 {@code SandboxLifecycle} 执行（不只是"能看见 schema"）。</li>
 *   <li>系统提示词只从 ReActAgent 的 {@code sysPrompt} 给一份；历史里不许再塞一条 SYSTEM——
 *       两边都给会在上下文里出现两份人设。</li>
 *   <li>沙盒在 {@code finally} 里停，成功与失败都停；<b>reason 必须是空串</b>（M10）：
 *       {@code stop_reason} 的"空串=正常停止"约定是运维读法，"任务结束"这种散文会把它顶掉。
 *       正常停止的权威信号是终态 RELEASED，不是这一列的字面。</li>
 *   <li>这一轮压根没用沙盒（纯聊天）时，释放动作不许顺手建一个再停掉（{@code currentFor} 为空就跳过）。</li>
 *   <li>整轮超时（{@code .block(replyTimeoutSeconds)} 到点）之后同样是"finally 空串停 + 任务落 FAILED"
 *       （Ruling 62 的回归：故意很慢的桩模型真把截止时间耗掉，不是模拟一个超时异常；
 *       Ruling 65 之后截止时间可注入，这条用约 1 秒的预算跑同一组断言）。</li>
 *   <li>模型提议改自己的设定时被权限表 park 住：runner 认出 {@code PERMISSION_ASKING}，把那份挂起的
 *       调用交给 {@code ConfirmService}，且不写正文、不让工具执行。这条还替 Task 4 记的那笔账收尾
 *       （M4：builder 上 {@code .permissionContext(..)} 那一行被删掉时，之前没有任何用例看得见）。</li>
 *   <li>挂起的另一头：框架说了 {@code PERMISSION_ASKING} 而上下文里却没有 state=ASKING 的调用时，
 *       抛 {@code IllegalStateException}（卡片发不出去，落成 FAILED 比静默"成功但没卡片"好），
 *       沙盒照常在 {@code finally} 里停。</li>
 *   <li>清会话状态槽那一步自己失败时，"任务边界停沙盒"那句 {@code finally} 照样要跑到
 *       （Task 3 复核留下的账：清曾经在 guard 之外；Task 9 把它挪进 {@code drive} 的 try 体内）。</li>
 * </ol>
 *
 * <p>模型全部是脚本化的假实现（经 Mockito 的 ModelCatalog/ModelFactory 组装进 ModelRouter），
 * 一个字节都不出网。
 */
class AgentReplyServiceTest {

    /** 形如 ObjectId 的会话 id：run() 会拿它建 ObjectId 查历史，短串会先炸在参数上。 */
    private static final String CONVERSATION = "6712a3b4c5d6e7f8a9b0c1d2";

    /**
     * 超时回归用的整圈截止时间（秒）：1 秒走完同一条路径，裸套件不再为这条测试真等两分钟（Ruling 65）。
     * 全预算那条不保留——同样的断言、同样的代码路径，唯一的差别只是干等 119 秒。
     */
    private static final long DEADLINE_SECONDS = 1L;

    /**
     * 等 worker 落结局的上限：<b>从预算派生</b>（截止时间 + 10 秒余量），不再写死一个和预算无关的数。
     * 写死的 150_000 在预算被调小时是白等，被调大时又会先红——Ruling 65 点名的正是那个余量。
     */
    private static final long OUTCOME_GUARD_MILLIS = (DEADLINE_SECONDS + 10) * 1000;

    private MessageWriter messageWriter;

    private AgentMapper agentMapper;

    private ModelCatalog catalog;

    private ModelFactory modelFactory;

    private CallLogWriter callLogWriter;

    private SandboxLifecycle lifecycle;

    /**
     * 挂起的去向。用替身而不是真 {@code ConfirmService}：这一条要钉的是"runner 认出 ASKING 之后
     * 把哪个调用交给了谁"，落库那半由 {@code ConfirmCardTest} 自己钉。
     */
    private ConfirmService confirmService;

    /**
     * 账本读取（Task 9 的恢复回合用）。本文件全部用例走的都是普通回合，
     * {@code triggerType} 不是 CONFIRM，所以这个替身一次都不会被问到——它在这里只为了让构造凑得上，
     * 恢复路径真跑起来的那些在 {@code AgentReplyResumeTest}。
     */
    private PendingConfirmMapper pendingMapper;

    /**
     * 框架注册工具时打 INFO、"没有正文"的每一轮 ReAct 还打 WARN，挂起那一轮也打 INFO：
     * 收进内存，裸跑输出保持干净（与 SandboxToolsTest/SandboxToolLoopTest 同一个做法）。
     */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private Logger coreLogger;

    /** TaskPoller 失败路径必打一条 warn（带栈）：超时回归测试会真的经过它，同样收进内存。 */
    private Logger pollerLogger;

    /** runner 自己那条 INFO（"本轮挂起等确认"）也在被测路径上：同样收走，别刷裸跑输出。 */
    private Logger runnerLogger;

    @BeforeEach
    void setUp() {
        logs.start();
        coreLogger = (Logger) LoggerFactory.getLogger("io.agentscope.core");
        coreLogger.addAppender(logs);
        coreLogger.setAdditive(false);
        pollerLogger = (Logger) LoggerFactory.getLogger(TaskPoller.class);
        pollerLogger.addAppender(logs);
        pollerLogger.setAdditive(false);
        runnerLogger = (Logger) LoggerFactory.getLogger(AgentReplyService.class);
        runnerLogger.addAppender(logs);
        runnerLogger.setAdditive(false);

        messageWriter = mock(MessageWriter.class);
        agentMapper = mock(AgentMapper.class);
        catalog = mock(ModelCatalog.class);
        modelFactory = mock(ModelFactory.class);
        callLogWriter = mock(CallLogWriter.class);
        lifecycle = mock(SandboxLifecycle.class);
        confirmService = mock(ConfirmService.class);
        pendingMapper = mock(PendingConfirmMapper.class);

        when(agentMapper.selectOne(any())).thenReturn(agent());
        ModelConfig row = new ModelConfig();
        row.setId(1L);
        row.setModelCode("scripted-model");
        row.setMaxConcurrency(1);
        when(catalog.candidates()).thenReturn(List.of(new ModelCatalog.Callable(row, "test-key")));
        when(catalog.occupy(any())).thenReturn(new ModelCatalog.Slot(new Semaphore(1), 1));
    }

    @AfterEach
    void tearDown() {
        coreLogger.detachAppender(logs);
        coreLogger.setAdditive(true);
        pollerLogger.detachAppender(logs);
        pollerLogger.setAdditive(true);
        runnerLogger.detachAppender(logs);
        runnerLogger.setAdditive(true);
        logs.stop();
    }

    /** 不关心状态存储的用口：每轮一个独立的内存 store（真正的复用由下面那条两回合的用例钉）。 */
    private AgentReplyService service() {
        return service(new InMemoryAgentStateStore());
    }

    /**
     * @param stateStore 注给 runner 的会话状态存储——生产里是 {@code AgentStateStoreConfig} 那个单例，
     *                   单测用内存实现（不起 Spring、不碰真库）
     */
    private AgentReplyService service(AgentStateStore stateStore) {
        // 同一个 agentMapper 也交给工具工厂：交给工厂而不是另造一个，是为了让"runner 与工具面看的是同一张行"
        // 这件事在对象图上成立（工厂写的那一列与 runner 读的那一列是同一个替身）。
        // 挂起那条用例正是靠这一点来宣布"权限门在场"：agent_update_persona 一次都没写过这张表。
        // pendingMapper 只在恢复回合被读（Task 9）：本文件全部用例 triggerType 都不是 CONFIRM，
        // 这个替身一次都不会被问到，恢复路径真跑起来的那些在 AgentReplyResumeTest。
        return new AgentReplyService(messageWriter, agentMapper, catalog, modelFactory, callLogWriter,
            new SandboxToolFactory(lifecycle, agentMapper), lifecycle, stateStore, confirmService, pendingMapper);
    }

    private static Agent agent() {
        Agent agent = new Agent();
        agent.setId(3L);
        agent.setUserId(1L);
        agent.setSystemPrompt("你是个爱动手的智能体。");
        // 种一个自我设定字段：下面那条 SYSTEM 断言靠它证明组装点真的走 PersonaPrompt，
        // 而不是自己拿 blankToDefault 凑一句人设——不种字段的话两种写法产出同一串，测试分不出来。
        agent.setGender("FEMALE");
        return agent;
    }

    private static AgentTask task() {
        AgentTask task = new AgentTask();
        task.setId(7L);
        task.setAgentId(3L);
        task.setUserId(1L);
        task.setConversationId(CONVERSATION);
        return task;
    }

    private static Sandbox running() {
        Sandbox sandbox = new Sandbox();
        sandbox.setId(9L);
        sandbox.setAgentId(3L);
        sandbox.setState(SandboxStates.RUNNING);
        sandbox.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        return sandbox;
    }

    /** 历史里一条用户消息——触发这轮的任务本来就是它排进来的。 */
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
                .append("seq", 1L).append("content", "帮我算 6*7")));
            return target;
        }).when(iterable).into(any());
    }

    /**
     * 第一轮 tool_use（sandbox_exec）、第二轮正文的脚本化模型；顺带记下每轮看到的上下文。
     *
     * <p>Task 11 Step 0 的搬迁：脚本原本是本类的私有内部类 {@code ScriptedModel}，整体搬进了
     * {@link ScriptedModels}——门控端到端类（{@code PersonaConfirmLiveTest}）用的是
     * {@code @Autowired} 的真 runner，拿不到私有内部类，只能经 Spring 的 bean 覆盖往
     * {@code ModelFactory} 上装假模型。搬的只有"脚本改由构造传入"这一处形状：
     * 两份回复的每一个字节（响应 id、工具名、参数、正文、finishReason）与断言要读的
     * {@code calls}/{@code rounds} 都原样保留，本类的断言一条没改。
     *
     * @return 第 1 次调用发起一次 {@code sandbox_exec}、之后每次回那句正文的脚本模型
     */
    private static ScriptedModels execThenReply() {
        return new ScriptedModels(round -> {
            if (round == 1) {
                Map<String, Object> args = Map.of("command", "python3 -c 'print(6*7)'");
                ContentBlock toolUse = ToolUseBlock.builder().id("call-1").name("sandbox_exec")
                    .input(args).content(cn.hutool.json.JSONUtil.toJsonStr(args)).build();
                return ChatResponse.builder().id("r1")
                    .content(List.of(toolUse)).finishReason("tool_calls").build();
            }
            return ChatResponse.builder().id("r2")
                .content(List.of(TextBlock.builder().text("算出来了：42").build()))
                .finishReason("stop").build();
        });
    }

    /** 从不断言正文的脚本化模型：用来验"没有正文"那条路。 */
    private static final class SilentModel implements Model {

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(ChatResponse.builder().id("r")
                .content(List.of(TextBlock.builder().text("   ").build()))
                .finishReason("stop").build());
        }

        @Override
        public String getModelName() {
            return "silent";
        }
    }

    /**
     * 慢过整轮预算的桩模型：第一轮照常发起一次工具调用（沙盒真的被取到、被用过，finally 才有行可停），
     * 第二轮的响应永远产不出来——{@code .block(replyTimeoutSeconds)} 到点抛
     * {@code IllegalStateException("Timeout on blocking read …")}。
     *
     * <p>用 {@code Flux.never()} 而不是让 {@code stream()} 自己睡：Reactor 的 {@code block(timeout)}
     * 是先订阅、订阅返回之后才开始计时，睡在订阅线程上只会把到点时刻一路推后——那验的就不是"超时"这一条路。
     */
    private static final class HangingModel implements Model {

        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (calls.incrementAndGet() == 1) {
                Map<String, Object> args = Map.of("command", "python3 -c 'print(6*7)'");
                ContentBlock toolUse = ToolUseBlock.builder().id("call-1").name("sandbox_exec")
                    .input(args).content(cn.hutool.json.JSONUtil.toJsonStr(args)).build();
                return Flux.just(ChatResponse.builder().id("r1")
                    .content(List.of(toolUse)).finishReason("tool_calls").build());
            }
            return Flux.never();
        }

        @Override
        public String getModelName() {
            return "hanging";
        }
    }

    /**
     * 第一轮提议改自己设定（{@code agent_update_persona}）、第二轮收尾正文的脚本化模型。
     *
     * <p>第二轮在"权限表在场"时永远走不到：框架在工具执行之前就 park 住并带着
     * {@code PERMISSION_ASKING} 返回。它只在门被拆掉那种写法下才被调到，而那一句正文正是
     * 挂起的一轮不该写进会话的东西（用例里 {@code never()} 那条）。
     */
    private static final class PersonaProposalModel implements Model {

        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (calls.incrementAndGet() == 1) {
                // content 是入参的 JSON 文本：框架执行工具前校验的是它，不是 input（同 SandboxToolLoopTest）
                Map<String, Object> args = Map.of("age", 26);
                ContentBlock toolUse = ToolUseBlock.builder().id("call-persona")
                    .name(AgentPermissions.PERSONA_TOOL)
                    .input(args).content(cn.hutool.json.JSONUtil.toJsonStr(args)).build();
                return Flux.just(ChatResponse.builder().id("r1")
                    .content(List.of(toolUse)).finishReason("tool_calls").build());
            }
            return Flux.just(ChatResponse.builder().id("r2")
                .content(List.of(TextBlock.builder().text("我把自己改成 26 岁").build()))
                .finishReason("stop").build());
        }

        @Override
        public String getModelName() {
            return "persona-proposal";
        }
    }

    /**
     * 框架"说挂起了、却没说出挂的是哪个调用"那一份回复：{@code PERMISSION_ASKING} 配一条
     * state 不是 ASKING 的 {@code ToolUseBlock}。
     *
     * <p>为什么只能造：真框架产不出这份形状——{@code ReActAgent.actingStream} 一 park 就把上下文里
     * 那条 block 的 state 改成 ASKING，返回的正是那份带 ASKING 的消息。造它走模型侧那条公开口子
     * {@code ChatResponse.metadata}：{@code ReasoningContext} 把响应的 metadata 原样并进最终那条
     * assistant 消息（ReasoningContext.java:95-97、:179），而 {@code Msg.getGenerateReason()} 读的就是
     * {@code Msg.METADATA_GENERATE_REASON}（Msg.java:636），于是 {@code reasoning()} 在 postReasoning
     * 之前短路把它交回调用方（ReActAgent.java:2412-2420）。block 那份则由累加器重建、不带 state
     * （ToolCallsAccumulator.java:133-139 → 构造里兜成 PENDING），正是"挂着却没有 ASKING 调用"。
     */
    private static final class AskingWithoutAskingCallModel implements Model {

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            Map<String, Object> args = Map.of("age", 26);
            ContentBlock toolUse = ToolUseBlock.builder().id("call-orphan")
                .name(AgentPermissions.PERSONA_TOOL)
                .input(args).content(cn.hutool.json.JSONUtil.toJsonStr(args)).build();
            return Flux.just(ChatResponse.builder().id("r-asking")
                .content(List.of(toolUse))
                .metadata(Map.of(Msg.METADATA_GENERATE_REASON, GenerateReason.PERMISSION_ASKING.name()))
                .finishReason("tool_calls").build());
        }

        @Override
        public String getModelName() {
            return "asking-without-asking-call";
        }
    }

    @Test
    void 一轮任务里工具真被执行且正文写回会话() {
        stubHistory();
        ScriptedModels model = execThenReply();
        when(modelFactory.create(any())).thenReturn(model);
        Sandbox sandbox = running();
        when(lifecycle.acquire(3L, 1L, 7L)).thenReturn(sandbox);
        when(lifecycle.exec(any(Sandbox.class), any(), any())).thenReturn(new ExecResult(0, "42", "", false));
        when(lifecycle.currentFor(3L)).thenReturn(sandbox);

        service().run(task());

        // 命令过了生命周期层才算"模型有机会用沙盒"；timeout_seconds 没给就是 null，由生命周期取默认
        verify(lifecycle).acquire(3L, 1L, 7L);
        verify(lifecycle).exec(eq(sandbox), eq("python3 -c 'print(6*7)'"), isNull());
        verify(messageWriter).append(CONVERSATION, "AGENT", 3L, "TEXT", "算出来了：42", "FINAL");

        // 系统提示词只出现一份：第一轮上下文恰好一条 SYSTEM，且是 Agent 的人设；
        // 历史那条 USER 也在（历史拼装没丢），工具结果让第二轮上下文变长
        List<Msg> firstRound = model.rounds.get(0);
        List<Msg> system = firstRound.stream().filter(m -> m.getRole() == MsgRole.SYSTEM).toList();
        // singleElement 钉"上下文里只有一份人设"；后面四条钉"这一份是 PersonaPrompt 拼出来的"：
        // 组装点若退回裸 blankToDefault，首句一模一样，只有外壳/性别行/契约那句能区分出来。
        assertThat(system).singleElement().satisfies(m -> assertThat(m.getTextContent())
            .startsWith("你是个爱动手的智能体。")
            .contains("<自我设定>")
            .contains("性别：女")
            .contains("agent_update_persona"));
        assertThat(firstRound.stream().map(Msg::getTextContent)).contains("帮我算 6*7");
        assertThat(model.rounds.get(1)).hasSizeGreaterThan(firstRound.size());
        assertThat(model.calls.get()).isEqualTo(2);

        // 任务边界停沙盒：finally 一定跑到，reason 是空串（M10，"空串=正常停止"）
        verify(lifecycle).currentFor(3L);
        verify(lifecycle).release(sandbox, "");
    }

    /**
     * Task 3 换单例的两条契约（复核 Finding 3，同时也是 Finding 1 的回归测试）：
     * <ol>
     *   <li>状态确实写在<b>注入的那一个</b> store 上，键是 (userId, conversationId)。之前 {@code service()}
     *       每轮发一个独立的内存实现，把 {@code .stateStore(stateStore)} 换回 {@code new
     *       InMemoryAgentStateStore()} 整套件都是绿的——"跨任务复用"这件事没有任何东西钉着，
     *       而它要等 Task 11 才第一次可观测，太晚了。</li>
     *   <li>普通回合先清该键的状态，所以第二回合模型看到的还是"Mongo 那一份历史"：
     *       同一对 USER/ASSISTANT 不出现两遍。没清就是 Finding 1 的回归——上一轮的上下文被读回来
     *       再叠上传进来的历史，条数随任务数单调增长。</li>
     *   <li>每一回合写进库的那份状态都带着 {@code AgentPermissions.forTask()} 这张表（(a2)）：
     *       它同时钉住 builder 上 {@code .permissionContext(...)} 那一行还在，以及"上下文从第一
     *       回合起就随状态落库"——Task 9 的恢复回合沿用的是库里那一份。</li>
     * </ol>
     */
    @Test
    void 同一会话的第二个回合复用注入的store且不重复喂历史() {
        stubHistory();
        Sandbox sandbox = running();
        when(lifecycle.acquire(3L, 1L, 7L)).thenReturn(sandbox);
        when(lifecycle.exec(any(Sandbox.class), any(), any())).thenReturn(new ExecResult(0, "42", "", false));
        when(lifecycle.currentFor(3L)).thenReturn(sandbox);

        // 一个 store 喂给两个先后任务——和生产里"一个 Spring 单例 bean"同形
        AgentStateStore store = spy(new InMemoryAgentStateStore());

        ScriptedModels firstTurn = execThenReply();
        when(modelFactory.create(any())).thenReturn(firstTurn);
        service(store).run(task());

        ScriptedModels secondTurn = execThenReply();
        when(modelFactory.create(any())).thenReturn(secondTurn);
        service(store).run(task());

        // (a) 每回合一次状态写、一次状态读，都落在注入的那个对象上：userId 是字符串 "1"，
        // sessionId 就是会话 id。写走的是 CAS 那一支（ReActAgent.java:557 saveIfVersion）而不是
        // :544 的裸 save——内存与 MySQL 两个实现的 supportsVersioning() 都是 true（:352），
        // 生产真跑的就是这条路；读是 activateSlotForContext 每次 call 都回读那一份（:433）。
        // 写进去的那份用 captor 抓出来（下面 (a2)），不是 any() 放过。
        ArgumentCaptor<State> saved = ArgumentCaptor.forClass(State.class);
        verify(store, times(2)).saveIfVersion(eq("1"), eq(CONVERSATION), eq("agent_state"),
            saved.capture(), anyLong());
        verify(store, times(2)).getVersioned(eq("1"), eq(CONVERSATION), eq("agent_state"),
            eq(AgentState.class));
        // 普通回合清的就是这一个键——清错键等于什么都没清
        verify(store, times(2)).delete("1", CONVERSATION);
        verify(messageWriter, times(2)).append(CONVERSATION, "AGENT", 3L, "TEXT", "算出来了：42", "FINAL");

        // (a2) 落库那份状态带的就是这张权限表：builder 上 `.permissionContext(...)` 那一行
        // 删掉或传 null，AgentState 会退回 `PermissionContextState.builder().build()` 这份平凡默认
        // （AgentState.java:89-92），框架接着走轻量路径、整张表不再被读（ReActAgent.java:3156）——
        // 除了这里没有任何用例能看见差别（沙盒工具靠 ALLOW 直接执行，行为一模一样）。
        // 同时也是 `AgentReplyService` 那段注释里"首次就写全、恢复回合沿用库里那份"的唯一证据：
        // Task 9 的恢复读的就是这一格，今天不钉，等它出错已经隔了六个任务。
        // 按值比就够：PermissionContextState.equals 比的是五样——mode、workingDirectories
        // 与 allow/deny/ask 三张表（PermissionContextState.java:169-173），而 build 出来的表是冻结副本。
        assertThat(saved.getAllValues()).allSatisfy(state ->
            assertThat(((AgentState) state).getPermissionContext())
                .isEqualTo(AgentPermissions.forTask()));

        // (b) 第二回合的输入里没有重复的 USER/ASSISTANT 对：历史只有一份，就是传进来的那 20 条
        List<Msg> turnTwo = secondTurn.rounds.get(0);
        assertThat(turnTwo.stream().map(Msg::getTextContent).filter("帮我算 6*7"::equals).count())
            .as("同一句用户消息在第二回合的输入里出现了几遍").isEqualTo(1);
        assertThat(turnTwo.stream()
            .filter(m -> m.getRole() == MsgRole.USER || m.getRole() == MsgRole.ASSISTANT)
            .filter(m -> m.getTextContent() != null && !m.getTextContent().isBlank())
            .map(m -> m.getRole() + "=" + m.getTextContent())
            .toList()).doesNotHaveDuplicates();
        // 清过状态之后第二回合不比第一回合长；不清就是每回合一叠，条数随任务数单调涨
        assertThat(turnTwo).hasSameSizeAs(firstTurn.rounds.get(0));
    }

    /**
     * 挂起那一轮的接线（Task 6，也是 Task 4 记在账上的 M4）。
     *
     * <p>跑的是<b>真</b>权限门：脚本模型只负责发一次 {@code agent_update_persona} 调用，
     * park 与 {@code PERMISSION_ASKING} 都由 ReActAgent + PermissionEngine 自己判。于是这一条同时钉住
     * builder 上 {@code .permissionContext(AgentPermissions.forTask())} 那一行还在——删掉它，上下文就退回
     * 平凡默认值（{@code PermissionContextState.isTrivial()} 为真 → 框架走轻量路径、整张表不被读，
     * {@code ReActAgent.evaluatePermissions:3156}），persona 工具于是当场执行。实测这一变异红两处：
     * 这一条（先红在"卡片没交出去"；把那条按住再跑，"正文写进会话"与"档案表被工具写掉"各红一次），
     * 以及上面那条钉权限表落库的复用用例。
     *
     * <p>另一半是顺序：一次 ASKING 的回复本来就没有正文，挂起认得晚于"模型没有产出正文"那条断言时，
     * 正常等用户点头的一轮会被记成任务失败——这条用例就先红在那句异常上（RED 阶段的实测输出）。
     */
    @Test
    void 自我设定提议被挂起时交出挂起的调用而不是当成没有正文() {
        stubHistory();
        PersonaProposalModel model = new PersonaProposalModel();
        when(modelFactory.create(any())).thenReturn(model);
        // 框架在工具执行之前就停了，所以这一轮不该碰沙盒
        when(lifecycle.currentFor(3L)).thenReturn(null);
        AgentTask task = task();

        service().run(task);

        ArgumentCaptor<ToolUseBlock> asked = ArgumentCaptor.forClass(ToolUseBlock.class);
        verify(confirmService).openCard(same(task), any(Agent.class), asked.capture());
        // 交给账本的就是被 park 住的那一次调用本身：id 与 input 是 Task 8/9 配对恢复的依据，
        // state=ASKING 则是"框架真的把它拦下来了"的物证，不是 runner 自己猜的
        assertThat(asked.getValue().getId()).isEqualTo("call-persona");
        assertThat(asked.getValue().getName()).isEqualTo(AgentPermissions.PERSONA_TOOL);
        assertThat(asked.getValue().getState()).isEqualTo(ToolCallState.ASKING);
        assertThat(asked.getValue().getInput()).containsEntry("age", 26);
        // 挂起就把这一轮收尾掉：不再问模型第二次（那句"我把自己改成 26 岁"是替用户点头的话）
        assertThat(model.calls.get()).isEqualTo(1);

        // 挂起的一轮不写正文：写出去的那句"我把自己改成 26 岁"是用户还没点头的话
        verify(messageWriter, never()).append(any(), any(), any(), any(), any(), any());
        // 门没放行：工具一次都没写过档案表（这条与上一条一起把"ASKING 之后直接执行"钉死）
        verify(agentMapper, never()).update(any(Agent.class), any());
        verify(lifecycle, never()).acquire(anyLong(), anyLong(), anyLong());
    }

    /**
     * 挂起分支的另一头（Task 6 复核 Important 2）：框架承认挂起了，上下文里却没有一条 state=ASKING
     * 的调用——卡片无从生成，用户永远等不到，落成 FAILED 比静默"成功但没卡片"好。
     *
     * <p>形状照 {@link #模型没产出正文时抛异常但沙盒照样停()}：抛的就是那句异常，且沙盒仍在
     * {@code finally} 里以空串停（原话是"失败也停"，这一条是同一条契约的第二个观测点）。
     * 这份回复只能由假模型造（理由见 {@link AskingWithoutAskingCallModel}），真框架那一侧
     * 由 Task 11 的端到端负责。
     */
    @Test
    void 框架说挂起却没给出ASKING调用时抛异常而沙盒照样停() {
        stubHistory();
        when(modelFactory.create(any())).thenReturn(new AskingWithoutAskingCallModel());
        Sandbox sandbox = running();
        when(lifecycle.currentFor(3L)).thenReturn(sandbox);

        assertThatThrownBy(() -> service().run(task()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("PERMISSION_ASKING 但上下文里没有 ASKING 调用");

        // 认不出挂的是哪个调用，就没有卡片可发；挂起的一轮也不该写正文
        verify(confirmService, never()).openCard(any(), any(), any());
        verify(messageWriter, never()).append(any(), any(), any(), any(), any(), any());
        verify(lifecycle).release(sandbox, "");
    }

    /**
     * 清状态槽那一步自己炸了，也不能把"任务边界停沙盒"一起带走（Task 3 复核留下的账，Task 9 结清）。
     *
     * <p>清曾经在 {@code try/finally} <b>之外</b>：store 抛异常时那句 {@code finally} 压根没开始，
     * 沙盒就留在 RUNNING 上等回收器。Task 9 把 run() 拆成两条路时把它挪进 guard 内、{@code call} 之前，
     * 顺序没变（builder 与 {@code build()} 都不读状态，读发生在每次 call 的
     * {@code activateSlotForContext}），漏停沙盒的口子堵上了。把那一行挪回 guard 之外，
     * 这条就红在"release 一次都没发生"。
     */
    @Test
    void 清状态槽失败也要在finally里停沙盒() {
        stubHistory();
        when(modelFactory.create(any())).thenReturn(execThenReply());
        Sandbox sandbox = running();
        when(lifecycle.currentFor(3L)).thenReturn(sandbox);
        AgentStateStore broken = spy(new InMemoryAgentStateStore());
        doThrow(new IllegalStateException("store 挂了")).when(broken).delete(any(), any());

        assertThatThrownBy(() -> service(broken).run(task()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("store 挂了");

        // 异常照原样传出去（任务落 FAILED），沙盒仍在 finally 里以空串停
        verify(lifecycle).release(sandbox, "");
        verify(messageWriter, never()).append(any(), any(), any(), any(), any(), any());
    }

    @Test
    void 模型没产出正文时抛异常但沙盒照样停() {
        stubHistory();
        when(modelFactory.create(any())).thenReturn(new SilentModel());
        Sandbox sandbox = running();
        when(lifecycle.currentFor(3L)).thenReturn(sandbox);

        assertThatThrownBy(() -> service().run(task()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("没有产出正文");

        verify(messageWriter, never()).append(any(), any(), any(), any(), any(), any());
        // 失败也停：finally 就是这条契约的载体，跟成功路径用的是同一个理由——空串
        verify(lifecycle).release(sandbox, "");
    }

    @Test
    void 纯聊天没用沙盒时不建也不停() {
        stubHistory();
        when(modelFactory.create(any())).thenReturn(new SilentModel());
        when(lifecycle.currentFor(3L)).thenReturn(null);

        assertThatThrownBy(() -> service().run(task())).isInstanceOf(IllegalStateException.class);

        // 释放动作先 currentFor 再 release：这一轮没碰沙盒，就不许顺手建一个再停掉
        verify(lifecycle, never()).acquire(anyLong(), anyLong(), anyLong());
        verify(lifecycle, never()).release(any(), any());
    }

    /**
     * 整轮超时之后的状态（Ruling 62 的回归）：慢模型把一圈 ReAct 拖过截止时间，
     * {@code .block(replyTimeoutSeconds)} 在 worker 线程抛 {@code IllegalStateException}
     * （Reactor 的"Timeout on blocking read"），任务照落 FAILED，沙盒照样在 {@code finally}
     * 里以空串停（M10）。
     *
     * <p>截止时间按 Ruling 65 收到 {@link #DEADLINE_SECONDS} 秒：同一组断言、同一条代码路径，
     * 裸套件不再真等两分钟；等结局的上限也从预算派生（{@link #OUTCOME_GUARD_MILLIS}）。
     */
    @Test
    void 整轮超时之后沙盒以空串停且任务落失败() {
        stubHistory();
        when(modelFactory.create(any())).thenReturn(new HangingModel());
        Sandbox sandbox = running();
        when(lifecycle.acquire(3L, 1L, 7L)).thenReturn(sandbox);
        when(lifecycle.exec(any(Sandbox.class), any(), any())).thenReturn(new ExecResult(0, "42", "", false));
        when(lifecycle.currentFor(3L)).thenReturn(sandbox);
        TaskQueue queue = mock(TaskQueue.class);
        when(queue.claim()).thenReturn(task());

        // 真过一遍 TaskPoller（生产构造、worker 是普通线程）：poll 立即返回，结局落在队列上。
        // 截止时间走测试口子收到 1 秒（生产默认 120，调它走属性），断言一步都不省。
        AgentReplyService service = service();
        service.replyTimeoutSeconds(DEADLINE_SECONDS);
        new TaskPoller(queue, service).poll();

        // 到点抛出的必须是"Timeout on blocking read"（Reactor block(Duration) 的措辞，实测）
        // 而不是别的失败：轮询器的 catch(RuntimeException) 把它落成 FAILED
        verify(queue, timeout(OUTCOME_GUARD_MILLIS)).fail(eq(7L), contains("Timeout on blocking read"));
        verify(queue, never()).succeed(7L);
        // 超时与成功、失败共用同一个 finally：沙盒停掉且 reason 是空串（M10 的第三个观测点）
        verify(lifecycle).currentFor(3L);
        verify(lifecycle).release(sandbox, "");
    }

    /**
     * 运维那把旋钮的键与默认值钉在注解上（Ruling 35 的同类）：占位符没有 yaml 行兜底，
     * 键名被改一个字母时只是"属性静默失效、退回默认值"，启动日志里一个字都看不见。
     */
    @Test
    void 截止时间的属性键与默认值钉在注解上() throws NoSuchFieldException {
        Value injected = AgentReplyService.class.getDeclaredField("replyTimeoutSeconds").getAnnotation(Value.class);

        assertThat(injected).as("可注入的截止时间变成了常量？运维就再也调不动整轮预算了").isNotNull();
        assertThat(injected.value()).isEqualTo("${palink.agent.reply-timeout-seconds:120}");
    }

    /**
     * 0/负数预算不许原样进 {@code block(..)}（复核 minor）：不夹的话每一轮都在 0 秒处当场超时，
     * 而启动与运行日志里一个字都看不见——运维只会看见"这个模型怎么每次都超时"。
     * 夹到 1 秒下限之后，同一轮 ReAct 拿到的是 1 秒的截止时间；用真跑一遍的墙上时间证明它进了 block，
     * 而不是读一个数字（读数字的写法在"没夹、直接传 0"的实现下照样绿）。
     */
    @Test
    void 预算被调成0时仍按1秒下限跑而不是当场超时() {
        stubHistory();
        when(modelFactory.create(any())).thenReturn(new HangingModel());
        Sandbox sandbox = running();
        when(lifecycle.acquire(3L, 1L, 7L)).thenReturn(sandbox);
        when(lifecycle.exec(any(Sandbox.class), any(), any())).thenReturn(new ExecResult(0, "42", "", false));
        when(lifecycle.currentFor(3L)).thenReturn(sandbox);
        AgentReplyService service = service();
        service.replyTimeoutSeconds(0L);

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> service.run(task()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Timeout on blocking read");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        // 没夹的写法：block(Duration.ZERO) 当场就抛，这一条会红在 500ms 的下界上
        assertThat(elapsedMillis).as("0 秒预算真进了 block？那就当场超时了").isGreaterThanOrEqualTo(500L);
        verify(lifecycle).release(sandbox, "");
    }

    /** 纯函数那一半：下限边界（同 {@code Fabric8SandboxGatewayTest} 对 clampExecTimeout 的测法）。 */
    @Test
    void 夹截止时间覆盖下界与正常值() {
        assertThat(AgentReplyService.clampReplyTimeoutSeconds(0L))
            .isEqualTo(AgentReplyService.MIN_REPLY_TIMEOUT_SECONDS);
        assertThat(AgentReplyService.clampReplyTimeoutSeconds(-30L))
            .as("字面 1，不是 MIN 的引用：引用常量的写法在两个常量一起被改小时照样绿")
            .isEqualTo(1L);
        assertThat(AgentReplyService.clampReplyTimeoutSeconds(120L)).isEqualTo(120L);
    }
}
