package com.virtheart.palink.core.agent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.hutool.json.JSONUtil;
import com.virtheart.palink.core.sandbox.ExecResult;
import com.virtheart.palink.core.sandbox.SandboxGateway.FileContent;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.core.sandbox.SandboxStates;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 模型发起 tool_use 时，工具必须真的被执行，且第二轮正文要交回调用方。
 *
 * <p>这是整条链路的收口断言：前面十几个 Task 建的是"能不能执行"，这一条验的是"模型有没有机会用它"。
 * 少了这一条，Agent 会表现为"会聊天但从不跑代码"，而且看不出任何报错。
 *
 * <p>假 Model 按调用次数发脚本：第一次发 tool_use（带 sandbox_exec 与入参），第二次发正文。
 * 第二轮收到的消息列表里必须已经有工具结果——那是 ReAct 循环真的在转的证据，
 * 所以这里把每轮的消息数记下来断言"变多了"，而不是只看最终文本。
 *
 * <p><b>实跑定下的三条（brief Step 5 末尾注记的对账，探针实测）</b>：
 * <ol>
 *   <li>假 Model 的 tool_use 必须带 {@code content}（入参 JSON 文本，真实 provider 的解析器
 *       也总是填它）。{@code ToolUseBlock} 只有 input 时，执行前的 schema 校验会拿
 *       {@code getContent()==null} 去校验并直接拒掉——工具方法一次都不会被调到，
 *       而模型照样收到"参数校验失败"的结果往下走，表现为"工具静默不执行"。</li>
 *   <li>{@code finishReason} 的取值对循环没有影响：2.0.3 的 ReAct 循环判"要不要继续"看的是
 *       上下文里有没有待执行的 {@code ToolUseBlock}（{@code ToolProvider} 那条 pending 链表），
 *       不是 finishReason 字串。这里仍照真实 provider 的风格填 {@code "tool_calls"}，
 *       但断言不依赖它。</li>
 *   <li>reassemble 出的 builder 必需项就是下面这一串：{@code name/model/toolkit}，
 *       会话落点靠 {@code defaultSessionId + stateStore} 显式给出（不显式给也能建，
 *       但会话键会退化成 agent name）。{@code maxIters} 是迭代上限：到顶后框架会再追加
 *       一次"总结"模型调用，所以 maxIters=4 的墙上调用数上限是 5 次模型 + 4 次工具。</li>
 * </ol>
 */
class SandboxToolLoopTest {

    /**
     * 框架注册工具时打 INFO、ReAct 生命周期可能打 debug：收进内存，裸跑输出保持只有测试自己的行。
     */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private Logger coreLogger;

    @BeforeEach
    void setUp() {
        logs.start();
        coreLogger = (Logger) LoggerFactory.getLogger("io.agentscope.core");
        coreLogger.addAppender(logs);
        coreLogger.setAdditive(false);
    }

    @AfterEach
    void tearDown() {
        coreLogger.detachAppender(logs);
        coreLogger.setAdditive(true);
        logs.stop();
    }

    /** 第一轮 tool_use、第二轮正文的脚本化模型。 */
    private static final class ScriptedModel implements Model {

        final AtomicInteger calls = new AtomicInteger();

        final List<Integer> roundSizes = new ArrayList<>();

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int round = calls.incrementAndGet();
            roundSizes.add(messages.size());
            ChatResponse response;
            if (round == 1) {
                // content 是入参的 JSON 文本：框架执行工具前校验的是它，不是 input（见类注释第 1 条）
                Map<String, Object> args = Map.of("command", "python3 -c 'print(6*7)'");
                ContentBlock toolUse = ToolUseBlock.builder().id("call-1").name("sandbox_exec")
                    .input(args).content(JSONUtil.toJsonStr(args)).build();
                response = ChatResponse.builder()
                    .id("r1").content(List.of(toolUse)).finishReason("tool_calls").build();
            }
            else {
                response = ChatResponse.builder()
                    .id("r2")
                    .content(List.of(TextBlock.builder().text("算出来了：42").build()))
                    .finishReason("stop").build();
            }
            return Flux.just(response);
        }

        @Override
        public String getModelName() {
            return "scripted";
        }
    }

    /** 一轮里发两次 sandbox_exec（两个不同命令）再收尾的脚本化模型：验"整轮只取一次沙盒"。 */
    private static final class TwoCallsModel implements Model {

        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (calls.incrementAndGet() == 1) {
                List<ContentBlock> uses = List.of(toolUse("call-1", "echo one"), toolUse("call-2", "echo two"));
                return Flux.just(ChatResponse.builder()
                    .id("r1").content(uses).finishReason("tool_calls").build());
            }
            return Flux.just(ChatResponse.builder()
                .id("r2")
                .content(List.of(TextBlock.builder().text("两条都跑完了").build()))
                .finishReason("stop").build());
        }

        /** content 是入参的 JSON 文本：框架执行工具前校验的是它，不是 input（见类注释第 1 条）。 */
        private static ContentBlock toolUse(String id, String command) {
            Map<String, Object> args = Map.of("command", command);
            return ToolUseBlock.builder().id(id).name("sandbox_exec")
                .input(args).content(JSONUtil.toJsonStr(args)).build();
        }

        @Override
        public String getModelName() {
            return "two-calls";
        }
    }

    /** 一轮里发两次 sandbox_read_file（两个不同路径）再收尾的脚本化模型：验"这对 safe 读只取一次沙盒"。 */
    private static final class TwoReadsModel implements Model {

        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (calls.incrementAndGet() == 1) {
                List<ContentBlock> uses = List.of(read("call-1", "a.txt"), read("call-2", "b.txt"));
                return Flux.just(ChatResponse.builder()
                    .id("r1").content(uses).finishReason("tool_calls").build());
            }
            return Flux.just(ChatResponse.builder()
                .id("r2")
                .content(List.of(TextBlock.builder().text("两份都读了").build()))
                .finishReason("stop").build());
        }

        /** content 是入参的 JSON 文本：框架执行工具前校验的是它，不是 input（见类注释第 1 条）。 */
        private static ContentBlock read(String id, String path) {
            Map<String, Object> args = Map.of("path", path);
            return ToolUseBlock.builder().id(id).name("sandbox_read_file")
                .input(args).content(JSONUtil.toJsonStr(args)).build();
        }

        @Override
        public String getModelName() {
            return "two-reads";
        }
    }

    /** 只发正文、从不发起 tool_use 的脚本化模型：验"这一轮没碰工具就一次都不取沙盒"。 */
    private static final class ChatOnlyModel implements Model {

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(ChatResponse.builder()
                .id("r1")
                .content(List.of(TextBlock.builder().text("今天不用动手").build()))
                .finishReason("stop").build());
        }

        @Override
        public String getModelName() {
            return "chat-only";
        }
    }

    private static Sandbox running() {
        Sandbox sandbox = new Sandbox();
        sandbox.setId(9L);
        sandbox.setAgentId(3L);
        sandbox.setState(SandboxStates.RUNNING);
        sandbox.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        return sandbox;
    }

    private static Agent agent() {
        Agent agent = new Agent();
        agent.setId(3L);
        agent.setUserId(1L);
        agent.setName("小联");
        agent.setSystemPrompt("你是个爱动手的智能体。");
        return agent;
    }

    @Test
    void 模型发起tool_use时工具真被执行且正文回得来() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any())).thenReturn(new ExecResult(0, "42", "", false));

        ScriptedModel model = new ScriptedModel();
        Toolkit toolkit = new SandboxToolFactory(lifecycle, mock(AgentMapper.class))
            .forTask(agent(), new SandboxCallContext(3L, 1L, 7L, "665f0c"));
        try (ReActAgent reactAgent = ReActAgent.builder()
            .name("palink-agent-3")
            .sysPrompt("你是个爱动手的智能体。")
            .model(model)
            .toolkit(toolkit)
            .maxIters(4)
            .defaultSessionId("665f0c")
            .stateStore(new InMemoryAgentStateStore())
            .build()) {

            Msg reply = reactAgent.call(
                List.of(Msg.builder().role(MsgRole.USER).textContent("帮我算 6*7").build()),
                RuntimeContext.builder().sessionId("665f0c").userId("1").build())
                .block(Duration.ofSeconds(30));

            assertThat(reply).isNotNull();
            assertThat(reply.getTextContent()).contains("42");
        }

        verify(lifecycle, times(1)).exec(any(Sandbox.class),
            org.mockito.ArgumentMatchers.eq("python3 -c 'print(6*7)'"), any());
        assertThat(model.calls.get()).isEqualTo(2);
        // 第二轮的消息比第一轮多：工具结果真的进了上下文，不是模型凭空自说自话
        assertThat(model.roundSizes.get(1)).isGreaterThan(model.roundSizes.get(0));
    }

    @Test
    void 沙盒那四个被tools_deny全摘后只剩自我设定工具() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        Agent denied = agent();
        denied.setToolsDeny("sandbox_exec,sandbox_write_file,sandbox_read_file,sandbox_list_files");

        Toolkit toolkit = new SandboxToolFactory(lifecycle, mock(AgentMapper.class))
            .forTask(denied, new SandboxCallContext(3L, 1L, 7L, "665f0c"));

        // 名单从"四个沙盒 + 自我设定"缩到"只剩自我设定那一条"：四个 sandbox_* 都能被 tools_deny 摘掉。
        // 这里仍是整集合断言——多注册或漏注册任何一条都红。
        assertThat(toolkit.getToolNames()).containsExactlyInAnyOrder(AgentPermissions.PERSONA_TOOL);
    }

    @Test
    void 自我设定工具被tools_deny摘掉时四个沙盒工具照常在场() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        Agent denied = agent();
        denied.setToolsDeny(AgentPermissions.PERSONA_TOOL);

        Toolkit toolkit = new SandboxToolFactory(lifecycle, mock(AgentMapper.class))
            .forTask(denied, new SandboxCallContext(3L, 1L, 7L, "665f0c"));

        // 与上面那条是一对反例：那条沙盒全被摘、剩自我设定；这条自我设定被摘、沙盒四个一个不少。
        // "改自己设定是自带能力、不吃 tools_allow"（spec §0 决定 5）不等于"黑名单也管不了它"——
        // 黑名单永远压过白名单是 AgentToolPolicy 的既有口径，管理员写了 agent_update_persona 就必须生效。
        // 整集合断言：摘的只有那一条，多摘少摘都红。
        assertThat(toolkit.getToolNames()).containsExactlyInAnyOrderElementsOf(SandboxToolFactory.TOOL_NAMES);
    }

    @Test
    void 一轮里两次工具调用只取一次沙盒() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any())).thenReturn(new ExecResult(0, "42", "", false));

        Toolkit toolkit = new SandboxToolFactory(lifecycle, mock(AgentMapper.class))
            .forTask(agent(), new SandboxCallContext(3L, 1L, 7L, "665f0c"));
        try (ReActAgent reactAgent = ReActAgent.builder()
            .name("palink-agent-3")
            .sysPrompt("你是个爱动手的智能体。")
            .model(new TwoCallsModel())
            .toolkit(toolkit)
            .maxIters(4)
            .defaultSessionId("665f0c")
            .stateStore(new InMemoryAgentStateStore())
            .build()) {

            Msg reply = reactAgent.call(
                List.of(Msg.builder().role(MsgRole.USER).textContent("跑两条命令").build()),
                RuntimeContext.builder().sessionId("665f0c").userId("1").build())
                .block(Duration.ofSeconds(30));

            assertThat(reply).isNotNull();
            assertThat(reply.getTextContent()).contains("两条都跑完了");
        }

        // 两次工具调用、一次 acquire：首次工具调用才取、整轮复用同一行（Ruling 61）。
        // 逐调用 acquire 的写法在这一条上会红成 2 次；多次 acquire 还有第二个代价——
        // 行被回收器收走时下一次调用会在轮中悄悄重建 Pod。
        verify(lifecycle, times(1)).acquire(anyLong(), anyLong(), anyLong());
        verify(lifecycle, times(2)).exec(any(Sandbox.class), anyString(), any());
    }

    @Test
    void 一轮里两次读文件只取一次沙盒且串行执行() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        CountDownLatch secondRead = new CountDownLatch(1);
        AtomicBoolean overlapped = new AtomicBoolean();
        when(lifecycle.readFile(any(Sandbox.class), anyString())).thenAnswer(invocation -> {
            if ("a.txt".equals(invocation.getArgument(1, String.class))) {
                // 探"这对 concurrencySafe 读有没有被框架并排调度"：并发时第二条几乎立刻就到
                // （countDown），串行（Ruling 64 在工厂里定下的形状）时它根本来不了，等满上限继续——
                // true 就是"两条被 Flux.mergeSequential 并排跑了"的铁证。
                overlapped.set(secondRead.await(1, TimeUnit.SECONDS));
            }
            else {
                secondRead.countDown();
            }
            return new FileContent("ok", false);
        });

        Toolkit toolkit = new SandboxToolFactory(lifecycle, mock(AgentMapper.class))
            .forTask(agent(), new SandboxCallContext(3L, 1L, 7L, "665f0c"));
        try (ReActAgent reactAgent = ReActAgent.builder()
            .name("palink-agent-3")
            .sysPrompt("你是个爱动手的智能体。")
            .model(new TwoReadsModel())
            .toolkit(toolkit)
            .maxIters(4)
            .defaultSessionId("665f0c")
            .stateStore(new InMemoryAgentStateStore())
            .build()) {

            Msg reply = reactAgent.call(
                List.of(Msg.builder().role(MsgRole.USER).textContent("读两份文件").build()),
                RuntimeContext.builder().sessionId("665f0c").userId("1").build())
                .block(Duration.ofSeconds(30));

            assertThat(reply.getTextContent()).contains("两份都读了");
        }

        // 两条读重叠执行 = 把 Ruling 61 要关的洞开回来（重复 acquire、行被收走后轮中重建 Pod）：
        // 沙盒是串行执行环境，工厂建的 Toolkit 必须 parallel(false)（Ruling 64 的根因处）
        assertThat(overlapped.get()).as("两次 sandbox_read_file 被并排调用了：Toolkit 的 parallel(false) 丢了").isFalse();
        // 一对读、一次 acquire：同一轮复用同一行（Ruling 61），串行形状也覆盖到
        verify(lifecycle, times(1)).acquire(anyLong(), anyLong(), anyLong());
        verify(lifecycle, times(2)).readFile(any(Sandbox.class), anyString());
    }

    @Test
    void 一轮里没有工具调用时一次沙盒都不取() {
        // 懒取的另一半：这一轮压根没碰工具（纯聊天），沙盒一次都不该取——那正是"别为可能用到建 Pod"
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);

        Toolkit toolkit = new SandboxToolFactory(lifecycle, mock(AgentMapper.class))
            .forTask(agent(), new SandboxCallContext(3L, 1L, 7L, "665f0c"));
        try (ReActAgent reactAgent = ReActAgent.builder()
            .name("palink-agent-3")
            .sysPrompt("你是个爱动手的智能体。")
            .model(new ChatOnlyModel())
            .toolkit(toolkit)
            .maxIters(4)
            .defaultSessionId("665f0c")
            .stateStore(new InMemoryAgentStateStore())
            .build()) {

            Msg reply = reactAgent.call(
                List.of(Msg.builder().role(MsgRole.USER).textContent("今天天气怎么样").build()),
                RuntimeContext.builder().sessionId("665f0c").userId("1").build())
                .block(Duration.ofSeconds(30));

            assertThat(reply.getTextContent()).contains("今天不用动手");
        }

        verify(lifecycle, never()).acquire(anyLong(), anyLong(), anyLong());
    }
}
