package com.virtheart.palink.core.agent;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.virtheart.palink.core.sandbox.ExecResult;
import com.virtheart.palink.core.sandbox.SandboxFailureException;
import com.virtheart.palink.core.sandbox.SandboxGateway.FileContent;
import com.virtheart.palink.core.sandbox.SandboxGateway.FileListing;
import com.virtheart.palink.core.sandbox.SandboxGateway.SandboxFileEntry;
import com.virtheart.palink.core.sandbox.SandboxInstructionException;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.core.sandbox.SandboxStates;
import com.virtheart.palink.core.sandbox.SandboxUnavailableException;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.AgentMapper;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 工具面验三件事：
 * 1) 四个工具的 schema 是"扁平 @ToolParam"推出来的正常 schema——
 *    之前探针证实过：controller 那种无注解 POJO 参数会推出 properties={} 的零参数 schema，
 *    模型只能调不能传参。这里断言 properties 里真有 command / timeout_seconds / path / content。
 * 2) 上下文（谁在调、哪个 Agent）不出现在 schema 里：它走构造注入，模型伪造不了。
 * 3) 拿不到沙盒时返回结构化失败而不是抛异常（spec §5），模型看得见才能收敛。
 *
 * <p>没有 acquire/release 工具：1:1 之后沙盒就是"这个 Agent 的执行环境"，
 * 起停由服务端在任务边界做。让模型管资源生命周期，它一定会忘记释放。
 *
 * <p>两处形状按实跑修正（brief Step 2 末尾两条注记的同类：改取法，不改断言语义）：
 * <ul>
 *   <li>{@code ToolUseBlock} 必须带上 {@code content}（入参的 JSON 文本）。框架校验的是
 *       {@code toolUseBlock.getContent()} 而不是 {@code param.getInput()}，只给 input 的调用
 *       会在执行前被"Parameter validation failed"挡下（探针实测：工具方法一次都不会被调到），
 *       真实 provider 的响应里 content 总是有的（OpenAI 兼容层的解析器就是这么填的）。</li>
 *   <li>工具返回的正文是"外层一对引号"的 JSON 文本：{@code DefaultToolResultConverter} 对
 *       String 返回值做的是 JSON 序列化（探针实测 {@code "{\"ok\":true}"}），所以解析前要拆掉
 *       那一层外层编码——见 {@link #payload(String)}。</li>
 * </ul>
 */
class SandboxToolsTest {

    /** 四个工具名，与 SandboxToolFactory 里那一列一致。 */
    private static final List<String> ALL = List.of(
        "sandbox_exec", "sandbox_write_file", "sandbox_read_file", "sandbox_list_files");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 失败路径各有一条 warn、框架注册工具时有一条 INFO：全部收进内存，裸跑输出保持干净
     * （照 TaskPollerTest 的做法）。
     */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private Logger coreLogger;

    private Logger toolsLogger;

    @BeforeEach
    void setUp() {
        logs.start();
        coreLogger = (Logger) LoggerFactory.getLogger("io.agentscope.core");
        toolsLogger = (Logger) LoggerFactory.getLogger(SandboxTools.class);
        coreLogger.addAppender(logs);
        coreLogger.setAdditive(false);
        toolsLogger.addAppender(logs);
        toolsLogger.setAdditive(false);
    }

    @AfterEach
    void tearDown() {
        coreLogger.detachAppender(logs);
        coreLogger.setAdditive(true);
        toolsLogger.detachAppender(logs);
        toolsLogger.setAdditive(true);
        logs.stop();
    }

    private static Sandbox running() {
        Sandbox sandbox = new Sandbox();
        sandbox.setId(9L);
        sandbox.setAgentId(3L);
        sandbox.setState(SandboxStates.RUNNING);
        sandbox.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        return sandbox;
    }

    private static Toolkit toolkit(SandboxLifecycle lifecycle, List<String> visible) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new SandboxTools(lifecycle,
            new SandboxCallContext(3L, 1L, 7L, "665f0c"), visible));
        return toolkit;
    }

    @Test
    void 四个工具都注册上了且名字对() {
        assertThat(toolkit(mock(SandboxLifecycle.class), ALL).getToolNames())
            .containsExactlyInAnyOrder("sandbox_exec", "sandbox_write_file", "sandbox_read_file", "sandbox_list_files");
    }

    @Test
    void exec的schema带command与timeout_seconds不带隐式上下文() {
        Toolkit toolkit = toolkit(mock(SandboxLifecycle.class), ALL);

        ToolSchema exec = toolkit.getToolSchemas().stream()
            .filter(schema -> "sandbox_exec".equals(schema.getName())).findFirst().orElseThrow();
        Map<String, Object> parameters = exec.getParameters();
        Map<String, Object> properties = castMap(parameters.get("properties"));
        List<String> required = castList(parameters.get("required"));

        assertThat(properties.keySet()).contains("command", "timeout_seconds");
        assertThat(properties.keySet()).doesNotContain("ctx", "agentId", "userId", "sandbox");
        assertThat(required).contains("command");
    }

    @Test
    void 执行成功时把stdout与退出码原样给模型() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any())).thenReturn(new ExecResult(0, "42", "", false));

        String result = call(toolkit(lifecycle, ALL), "sandbox_exec", Map.of("command", "python3 -c 'print(6*7)'"));

        JSONObject json = payload(result);
        assertThat(json.getBool("ok")).isTrue();
        assertThat(json.getStr("stdout")).isEqualTo("42");
        assertThat(json.getInt("exit_code")).isZero();
        assertThat(json.getBool("truncated")).isFalse();
    }

    @Test
    void 起不到沙盒时返回结构化失败而不是抛异常() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong()))
            .thenThrow(new SandboxUnavailableException("集群池资源不足：orbstack 可用 0毫核/0MB"));

        String result = call(toolkit(lifecycle, ALL), "sandbox_exec", Map.of("command", "ls"));

        JSONObject json = payload(result);
        assertThat(json.getBool("ok")).isFalse();
        assertThat(json.getStr("reason")).isEqualTo("SANDBOX_UNAVAILABLE");
        assertThat(json.getStr("detail")).contains("集群池资源不足");
        // 生命周期拒绝（LIFECYCLE_REFUSAL）是"配置/稍后再来"，不是"集群坏了"：模型侧要说清等一等再来
        assertThat(json.getStr("detail")).contains("稍后再试");
    }

    @Test
    void 白名单外的工具被工厂摘掉模型根本看不见() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        Agent onlyRead = new Agent();
        onlyRead.setId(3L);
        onlyRead.setToolsAllow("sandbox_read_file");

        Toolkit toolkit = new SandboxToolFactory(lifecycle, mock(AgentMapper.class))
            .forTask(onlyRead, new SandboxCallContext(3L, 1L, 7L, "665f0c"));

        // 白名单只摘沙盒那四个：改自己设定不吃 tools_allow（spec §0 决定 5），所以它一直都在名单里。
        // 仍是整集合断言：除了这两条，多一个少一个都红。
        assertThat(toolkit.getToolNames()).containsExactlyInAnyOrder(
            "sandbox_read_file", AgentPermissions.PERSONA_TOOL);
    }

    @Test
    void 名字不在可见列里时直接调用也只回TOOL_NOT_REGISTERED() {
        // 这一条验的是 SandboxTools 自己的兜底：就算有人绕过工厂直接调方法，也不会打到沙盒
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        SandboxTools tools = new SandboxTools(lifecycle,
            new SandboxCallContext(3L, 1L, 7L, "665f0c"), List.of("sandbox_read_file"));

        String refused = tools.exec("ls", null);

        JSONObject json = JSONUtil.parseObj(refused);
        assertThat(json.getBool("ok")).isFalse();
        assertThat(json.getStr("reason")).isEqualTo("TOOL_NOT_REGISTERED");
        verifyNoInteractions(lifecycle);
    }

    @Test
    void 指令级拒绝把detail原样喂回让模型改指令() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any()))
            .thenThrow(new SandboxInstructionException(400, "/exec", "路径越界：command 里的重定向写到工作目录之外", false));

        JSONObject json = payload(call(toolkit(lifecycle, ALL), "sandbox_exec", Map.of("command", "echo x > /etc/y")));

        assertThat(json.getBool("ok")).isFalse();
        assertThat(json.getStr("reason")).isEqualTo("INSTRUCTION_REJECTED");
        // 模型得看到容器的原话才能自己改指令，不能看到一句我们转述过的概括
        assertThat(json.getStr("detail")).isEqualTo("路径越界：command 里的重定向写到工作目录之外");
        assertThat(json.getBool("retryable")).isFalse();
    }

    @Test
    void 沙盒正忙时劝模型稍后再发而不是改指令() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any()))
            .thenThrow(new SandboxInstructionException(400, "/exec", "sandbox busy: another command is running", true));

        JSONObject json = payload(call(toolkit(lifecycle, ALL), "sandbox_exec", Map.of("command", "ls")));

        assertThat(json.getBool("ok")).isFalse();
        assertThat(json.getBool("retryable")).isTrue();
        // 忙不是指令的错：措辞要明确劝"退避后原样重发"，否则模型会去改写一条本来就对的指令
        assertThat(json.getStr("detail")).contains("sandbox busy");
        assertThat(json.getStr("detail")).contains("重发");
    }

    @Test
    void 一轮里多次工具调用只取一次沙盒() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any())).thenReturn(new ExecResult(0, "42", "", false));
        when(lifecycle.readFile(any(Sandbox.class), eq("src/main.py"))).thenReturn(new FileContent("print(42)\n", false));
        Toolkit toolkit = toolkit(lifecycle, ALL);

        assertThat(payload(call(toolkit, "sandbox_exec", Map.of("command", "ls"))).getBool("ok")).isTrue();
        assertThat(payload(call(toolkit, "sandbox_read_file", Map.of("path", "src/main.py"))).getBool("ok")).isTrue();

        // 首次调用才 acquire、整轮复用同一行（Ruling 61）：逐调用 acquire 的写法在这一条上会红成 2 次
        verify(lifecycle, times(1)).acquire(anyLong(), anyLong(), anyLong());
    }

    @Test
    void 两个线程同时读文件时沙盒也只取一次() throws Exception {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        AtomicInteger acquires = new AtomicInteger();
        CountDownLatch firstInside = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenAnswer(invocation -> {
            if (acquires.incrementAndGet() == 1) {
                firstInside.countDown();
                releaseFirst.await(10, TimeUnit.SECONDS);
            }
            return running();
        });
        when(lifecycle.readFile(any(Sandbox.class), anyString())).thenReturn(new FileContent("ok", false));
        SandboxTools tools = new SandboxTools(lifecycle,
            new SandboxCallContext(3L, 1L, 7L, "665f0c"), ALL);

        // 复现框架的默认形状：ToolkitConfig.parallel 默认为 true（2.0.3 源码实测），一整批
        // concurrencySafe 的读工具会被 Flux.mergeSequential 并排跑。这里不靠框架调度，直接让两个
        // 线程压 sandbox(String) 的 check-then-set——同一扇竞态窗口，但闸门能确定地摆出来。
        AtomicReference<String> firstResult = new AtomicReference<>();
        AtomicReference<String> secondResult = new AtomicReference<>();
        Thread first = new Thread(() -> firstResult.set(tools.readFile("a.txt")), "sandbox-read-a");
        Thread second = new Thread(() -> secondResult.set(tools.readFile("b.txt")), "sandbox-read-b");
        try {
            first.start();
            assertThat(firstInside.await(10, TimeUnit.SECONDS)).isTrue();
            second.start();
            // 等"证据"不等"时间"：坏版（无同步）的证据 = 第二线程也进了 acquire（计数到 2）；
            // 好版（Ruling 64 的双重检查）的证据 = 它被挡在临界区外（BLOCKED——第一线程停在
            // acquire 里全程握着监视器）。两者都是必达状态；上限只为兜住"构造错了"，不参与胜负。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (acquires.get() < 2 && second.getState() != Thread.State.BLOCKED) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("第二线程既没进 acquire 也没卡在临界区，测试构造有问题");
                }
                Thread.onSpinWait();
            }
            releaseFirst.countDown();
            first.join(10_000);
            second.join(10_000);
            assertThat(first.isAlive()).as("第一个读没跑完").isFalse();
            assertThat(second.isAlive()).as("第二个读没跑完").isFalse();
        }
        finally {
            releaseFirst.countDown();
        }
        assertThat(payload(firstResult.get()).getBool("ok")).isTrue();
        assertThat(payload(secondResult.get()).getBool("ok")).isTrue();

        // 同一实例、同一轮里的两个并发读只许取一次沙盒：首次才 acquire、整轮复用（Ruling 61）。
        // 缓存的正确性不许依赖调用方的 Toolkit 配置（Ruling 64 的兜底）——无同步的写法在这里红成 2 次
        verify(lifecycle, times(1)).acquire(anyLong(), anyLong(), anyLong());
    }

    @Test
    void acquire失败之后的调用复用同一条失败不再取一次() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenThrow(
            new SandboxUnavailableException("沙盒 9 已被并发改走（回收器或另一个请求），本次不复用；请稍后重试"));
        SandboxTools tools = new SandboxTools(lifecycle,
            new SandboxCallContext(3L, 1L, 7L, "665f0c"), ALL);

        JSONObject first = JSONUtil.parseObj(tools.readFile("a.txt"));
        assertThat(first.getBool("ok")).isFalse();
        assertThat(first.getStr("reason")).isEqualTo("SANDBOX_UNAVAILABLE");
        // LIFECYCLE_REFUSAL 的模型措辞原样保留：不新造档位，也不落成 TOOL_ERROR
        assertThat(first.getStr("detail")).contains("回收器或另一个请求");
        assertThat(first.getStr("detail")).contains("稍后再试");

        JSONObject second = JSONUtil.parseObj(tools.readFile("b.txt"));
        assertThat(second.getBool("ok")).isFalse();
        assertThat(second.getStr("reason")).isEqualTo("SANDBOX_UNAVAILABLE");
        assertThat(second.getStr("detail")).contains("回收器或另一个请求");

        // 失败的那一次也要缓存（Ruling 64 的 adopted minor）：整轮复用同一条失败，
        // 第二次调用不许再试 acquire——重试成功就等于在轮中悄悄重建了一个 Pod
        verify(lifecycle, times(1)).acquire(anyLong(), anyLong(), anyLong());
        verify(lifecycle, never()).readFile(any(Sandbox.class), anyString());
    }

    /**
     * 负缓存只记一条日志（复核 minor）：acquire 失败被缓存之后，整轮里每次工具调用都会复用同一条失败，
     * 而 WARN 不许跟着每次调用重刷——一次 acquire 失败在模型侧就是"每调一次工具就来一行"，
     * 日志被冲成噪声。返回值一字不变：每一次都还是 {@code {ok:false, reason:"SANDBOX_UNAVAILABLE", …}}。
     */
    @Test
    void 缓存的acquire失败整轮只记一条WARN而每次调用都还回结构化失败() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong()))
            .thenThrow(new SandboxUnavailableException("集群池资源不足：orbstack 可用 0毫核/0MB"));
        SandboxTools tools = new SandboxTools(lifecycle,
            new SandboxCallContext(3L, 1L, 7L, "665f0c"), ALL);

        JSONObject first = JSONUtil.parseObj(tools.readFile("a.txt"));
        JSONObject second = JSONUtil.parseObj(tools.writeFile("b.txt", "x"));
        JSONObject third = JSONUtil.parseObj(tools.exec("ls", null));

        for (JSONObject json : List.of(first, second, third)) {
            assertThat(json.getBool("ok")).isFalse();
            assertThat(json.getStr("reason")).isEqualTo("SANDBOX_UNAVAILABLE");
            assertThat(json.getStr("detail")).contains("集群池资源不足");
        }
        verify(lifecycle, times(1)).acquire(anyLong(), anyLong(), anyLong());

        assertThat(logs.list.stream()
            .filter(event -> event.getLevel() == Level.WARN)
            .filter(event -> SandboxTools.class.getName().equals(event.getLoggerName()))
            .map(ILoggingEvent::getFormattedMessage))
            .as("缓存的那一条失败整轮只记一次：复用路径的每次调用都不许再刷一行")
            .hasSize(1);
    }

    @Test
    void 执行途中沙箱级失败只上报不重建() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any()))
            .thenThrow(new SandboxUnavailableException(SandboxFailureException.Reason.HTTP_ERROR, "/exec", 502,
                "沙箱执行面返回 502：集群 orbstack 的 Pod sbx-a3-s9 不可用"));
        Toolkit toolkit = toolkit(lifecycle, ALL);

        JSONObject json = payload(call(toolkit, "sandbox_exec", Map.of("command", "ls")));

        assertThat(json.getBool("ok")).isFalse();
        assertThat(json.getStr("reason")).isEqualTo("SANDBOX_UNAVAILABLE");
        assertThat(json.getStr("detail")).contains("502");

        // 同一轮里的第二次调用仍拿这一行去执行（缓存的行被收走也只如实报失败，不重新 acquire）：
        // "这个 Pod 真没了"是回收器对账的活儿（一个 404 可能只是 RBAC 没给 pods/proxy），
        // 工具层只上报、绝不在失败后自己再 acquire 一次（那等于把一次 5xx 读成重建指令）
        JSONObject again = payload(call(toolkit, "sandbox_exec", Map.of("command", "ls")));
        assertThat(again.getStr("reason")).isEqualTo("SANDBOX_UNAVAILABLE");
        verify(lifecycle, times(1)).acquire(anyLong(), anyLong(), anyLong());
        verify(lifecycle, never()).release(any(), anyString());
    }

    @Test
    void 运行时异常也收口成TOOL_ERROR而不是丢给模型() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any()))
            .thenThrow(new IllegalStateException("网关里的非沙箱失败"));

        JSONObject json = payload(call(toolkit(lifecycle, ALL), "sandbox_exec", Map.of("command", "ls")));

        // 不是两档沙箱失败的那一类运行时异常也要收口：模型拿到异常栈不会收敛
        assertThat(json.getBool("ok")).isFalse();
        assertThat(json.getStr("reason")).isEqualTo("TOOL_ERROR");
        assertThat(json.getStr("detail")).contains("IllegalStateException");
    }

    @Test
    void 读文件把截断摆上台面且不冒名报文件大小() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.readFile(any(Sandbox.class), eq("src/main.py")))
            .thenReturn(new FileContent("print(42)\n", false), new FileContent("开头那一段", true));

        JSONObject whole = payload(call(toolkit(lifecycle, ALL), "sandbox_read_file", Map.of("path", "src/main.py")));
        assertThat(whole.getBool("ok")).isTrue();
        assertThat(whole.getStr("content")).isEqualTo("print(42)\n");
        assertThat(whole.getBool("truncated")).isFalse();
        assertThat(whole.containsKey("note")).isFalse();

        JSONObject cut = payload(call(toolkit(lifecycle, ALL), "sandbox_read_file", Map.of("path", "src/main.py")));
        assertThat(cut.getBool("truncated")).isTrue();
        assertThat(cut.getStr("content")).isEqualTo("开头那一段");
        assertThat(cut.getStr("note")).contains("截断");
        // 不许报 size：容器侧那个 size 是"这次产出多少字节"而不是文件长度，报出来必然被读成文件大小
        // （Task 11 ⑤）；判断全文只能靠 truncated 这一位
        assertThat(cut.containsKey("size")).isFalse();
    }

    @Test
    void 列目录给出条目并显式说明截断() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.listFiles(any(Sandbox.class), eq("."))).thenReturn(
            new FileListing(List.of(new SandboxFileEntry("main.py", false, 10)), false),
            new FileListing(List.of(
                new SandboxFileEntry("main.py", false, 10), new SandboxFileEntry("data", true, 0)), true));
        Toolkit toolkit = toolkit(lifecycle, ALL);

        // 未截断的一侧与 readFile 对称：不许有 note 说"被截断了"
        JSONObject whole = payload(call(toolkit, "sandbox_list_files", Map.of()));
        assertThat(whole.getBool("ok")).isTrue();
        assertThat(whole.getStr("path")).isEqualTo(".");
        assertThat(whole.getJSONArray("entries")).hasSize(1);
        assertThat(whole.getBool("truncated")).isFalse();
        assertThat(whole.containsKey("note")).isFalse();

        JSONObject cut = payload(call(toolkit, "sandbox_list_files", Map.of()));

        assertThat(cut.getBool("ok")).isTrue();
        assertThat(cut.getStr("path")).isEqualTo(".");
        assertThat(cut.getJSONArray("entries")).hasSize(2);
        assertThat(cut.getJSONArray("entries").getJSONObject(0).getStr("name")).isEqualTo("main.py");
        assertThat(cut.getJSONArray("entries").getJSONObject(0).getBool("dir")).isFalse();
        assertThat(cut.getJSONArray("entries").getJSONObject(0).getLong("size")).isEqualTo(10L);
        assertThat(cut.getJSONArray("entries").getJSONObject(1).getBool("dir")).isTrue();
        assertThat(cut.getBool("truncated")).isTrue();
        assertThat(cut.getStr("note")).contains("截断");
    }

    @Test
    void 写文件的bytes按UTF8字节数算() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        String content = "中文abc";

        JSONObject json = payload(call(toolkit(lifecycle, ALL), "sandbox_write_file",
            Map.of("path", "a.txt", "content", content)));

        assertThat(json.getBool("ok")).isTrue();
        // 报"字节"就要真的是字节：String.length() 对 CJK 数的是 UTF-16 码元，5 不是 9
        assertThat(json.getInt("bytes")).isEqualTo(9);
        verify(lifecycle).writeFile(any(Sandbox.class), eq("a.txt"), eq(content));
    }

    @Test
    void 执行输出被截断时显式说明不是全文() {
        SandboxLifecycle lifecycle = mock(SandboxLifecycle.class);
        when(lifecycle.acquire(anyLong(), anyLong(), anyLong())).thenReturn(running());
        when(lifecycle.exec(any(Sandbox.class), anyString(), any()))
            .thenReturn(new ExecResult(124, "部分输出", "", true));

        JSONObject json = payload(call(toolkit(lifecycle, ALL), "sandbox_exec", Map.of("command", "sleep 999")));

        assertThat(json.getBool("truncated")).isTrue();
        assertThat(json.getStr("note")).contains("截断");
        assertThat(json.getInt("exit_code")).isEqualTo(124);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<String> castList(Object value) {
        return value == null ? List.of() : (List<String>) value;
    }

    /**
     * 通过 Toolkit 的真实调用路径打进去，而不是直接调 Java 方法——要验的是"模型调它会怎样"。
     *
     * @param toolkit 已注册工具的 toolkit
     * @param name    工具名
     * @param input   模型给入参
     * @return 工具返回的正文（第一个 TextBlock 的文本，可能是外层带引号的 JSON 文本）
     */
    private static String call(Toolkit toolkit, String name, Map<String, Object> input) {
        ToolUseBlock use = ToolUseBlock.builder().id("call-1").name(name).input(input)
            .content(JSONUtil.toJsonStr(input)).build();
        ToolResultBlock block = toolkit.callTool(ToolCallParam.builder().toolUseBlock(use).input(input).build())
            .block(Duration.ofSeconds(10));
        assertThat(block).as("工具调用必须有返回").isNotNull();
        return block.getOutput().stream()
            .filter(TextBlock.class::isInstance)
            .map(TextBlock.class::cast)
            .map(TextBlock::getText)
            .findFirst()
            .orElseThrow(() -> new AssertionError("返回里没有文本块：" + block.getOutput()));
    }

    /**
     * 工具正文 → JSON 对象。
     *
     * <p>框架对 String 返回值的处理是 {@code DefaultToolResultConverter} 的 JSON 序列化，
     * 模型看到的正文是"外层一对引号"的 JSON 文本（探针实测：{@code {"ok":true,…}} 被渲染成
     * {@code "{\"ok\":true,…}"}）。这里只拆掉那一层外层编码，断言语义不变——ok / stdout /
     * exit_code 仍是它们该有的值。直接 Java 调用（不经框架）拿到的就是内层原文，两条路都走这里。
     */
    private static JSONObject payload(String toolText) {
        try {
            JsonNode node = MAPPER.readTree(toolText);
            return JSONUtil.parseObj(node.isTextual() ? node.asText() : toolText);
        }
        catch (JsonProcessingException ex) {
            throw new AssertionError("工具正文不是可解析的 JSON：" + toolText, ex);
        }
    }
}
