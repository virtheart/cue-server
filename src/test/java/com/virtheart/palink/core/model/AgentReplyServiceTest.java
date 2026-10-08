package com.virtheart.palink.core.model;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.virtheart.palink.core.agent.SandboxToolFactory;
import com.virtheart.palink.core.sandbox.ExecResult;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.core.sandbox.SandboxStates;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.entity.ModelConfig;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务边界那一轮的接线：历史拼装 → 带沙盒工具跑一圈 ReAct → 正文写回会话 → <b>finally 里停沙盒</b>。
 *
 * <p>这四条是 Task 15 的整段契约，逐条钉住：
 * <ol>
 *   <li>模型发起 tool_use 时，工具真的通过 {@code SandboxLifecycle} 执行（不只是"能看见 schema"）。</li>
 *   <li>系统提示词只从 ReActAgent 的 {@code sysPrompt} 给一份；历史里不许再塞一条 SYSTEM——
 *       两边都给会在上下文里出现两份人设。</li>
 *   <li>沙盒在 {@code finally} 里停，成功与失败都停；<b>reason 必须是空串</b>（M10）：
 *       {@code stop_reason} 的"空串=正常停止"约定是运维读法，"任务结束"这种散文会把它顶掉。
 *       正常停止的权威信号是终态 RELEASED，不是这一列的字面。</li>
 *   <li>这一轮压根没用沙盒（纯聊天）时，释放动作不许顺手建一个再停掉（{@code currentFor} 为空就跳过）。</li>
 * </ol>
 *
 * <p>模型全部是脚本化的假实现（经 Mockito 的 ModelCatalog/ModelFactory 组装进 ModelRouter），
 * 一个字节都不出网。
 */
class AgentReplyServiceTest {

    /** 形如 ObjectId 的会话 id：run() 会拿它建 ObjectId 查历史，短串会先炸在参数上。 */
    private static final String CONVERSATION = "6712a3b4c5d6e7f8a9b0c1d2";

    private MessageWriter messageWriter;

    private AgentMapper agentMapper;

    private ModelCatalog catalog;

    private ModelFactory modelFactory;

    private CallLogWriter callLogWriter;

    private SandboxLifecycle lifecycle;

    /**
     * 框架注册工具时打 INFO、"没有正文"的每一轮 ReAct 还打 WARN：收进内存，裸跑输出保持干净
     * （与 SandboxToolsTest/SandboxToolLoopTest 同一个做法）。
     */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private Logger coreLogger;

    @BeforeEach
    void setUp() {
        logs.start();
        coreLogger = (Logger) LoggerFactory.getLogger("io.agentscope.core");
        coreLogger.addAppender(logs);
        coreLogger.setAdditive(false);

        messageWriter = mock(MessageWriter.class);
        agentMapper = mock(AgentMapper.class);
        catalog = mock(ModelCatalog.class);
        modelFactory = mock(ModelFactory.class);
        callLogWriter = mock(CallLogWriter.class);
        lifecycle = mock(SandboxLifecycle.class);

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
        logs.stop();
    }

    private AgentReplyService service() {
        return new AgentReplyService(messageWriter, agentMapper, catalog, modelFactory, callLogWriter,
            new SandboxToolFactory(lifecycle), lifecycle);
    }

    private static Agent agent() {
        Agent agent = new Agent();
        agent.setId(3L);
        agent.setUserId(1L);
        agent.setSystemPrompt("你是个爱动手的智能体。");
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

    /** 第一轮 tool_use（sandbox_exec）、第二轮正文的脚本化模型；顺带记下每轮看到的上下文。 */
    private static final class ScriptedModel implements Model {

        final AtomicInteger calls = new AtomicInteger();

        final List<List<Msg>> rounds = new ArrayList<>();

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            rounds.add(messages);
            if (calls.incrementAndGet() == 1) {
                Map<String, Object> args = Map.of("command", "python3 -c 'print(6*7)'");
                ContentBlock toolUse = ToolUseBlock.builder().id("call-1").name("sandbox_exec")
                    .input(args).content(cn.hutool.json.JSONUtil.toJsonStr(args)).build();
                return Flux.just(ChatResponse.builder().id("r1")
                    .content(List.of(toolUse)).finishReason("tool_calls").build());
            }
            return Flux.just(ChatResponse.builder().id("r2")
                .content(List.of(TextBlock.builder().text("算出来了：42").build()))
                .finishReason("stop").build());
        }

        @Override
        public String getModelName() {
            return "scripted";
        }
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

    @Test
    void 一轮任务里工具真被执行且正文写回会话() {
        stubHistory();
        ScriptedModel model = new ScriptedModel();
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
        assertThat(system).singleElement().satisfies(m ->
            assertThat(m.getTextContent()).isEqualTo("你是个爱动手的智能体。"));
        assertThat(firstRound.stream().map(Msg::getTextContent)).contains("帮我算 6*7");
        assertThat(model.rounds.get(1)).hasSizeGreaterThan(firstRound.size());
        assertThat(model.calls.get()).isEqualTo(2);

        // 任务边界停沙盒：finally 一定跑到，reason 是空串（M10，"空串=正常停止"）
        verify(lifecycle).currentFor(3L);
        verify(lifecycle).release(sandbox, "");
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
}