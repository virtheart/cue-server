package com.virtheart.palink.core.agent;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.virtheart.palink.core.sandbox.ExecResult;
import com.virtheart.palink.core.sandbox.SandboxFailureException;
import com.virtheart.palink.core.sandbox.SandboxGateway.FileContent;
import com.virtheart.palink.core.sandbox.SandboxGateway.FileListing;
import com.virtheart.palink.core.sandbox.SandboxInstructionException;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.core.sandbox.SandboxUnavailableException;
import com.virtheart.palink.entity.Sandbox;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;

/**
 * 沙盒的四个工具。每个任务实例化一个（ctx 在构造里），实例本身不跨任务共享；
 * 沙盒行是懒取的、缓存在这个实例里，缓存自身的线程安全不依赖调用方的 Toolkit 配置（Ruling 61/64）。
 *
 * <p>参数一律扁平 {@code @ToolParam}——这不是风格问题：无注解的 POJO 参数推出来的 schema 是
 * {@code properties={}}，模型只能调不能传参（探针实测结论）。
 *
 * <p>沙盒失败与运行时异常都在这里收口成结构化 JSON：模型拿到异常栈不会收敛，只会再试一次或原地打转。
 * 边界要说清，别把这句读成"这个方法永远不往外丢异常"：收的是 {@link SandboxFailureException}（两档）
 * 与 {@link RuntimeException}，{@code Error} 照原样逃；而且收口的是"被接住的那一次抛出"，
 * 从 {@code catch} 体内再抛出来的东西同样会逃。失败按 {@link SandboxFailureException} 的两档
 * 分开处置（spec §5），判档只读结构化的 {@code reason()}/{@code status()}，不匹配消息字串：
 * <ul>
 *   <li>{@link SandboxInstructionException}（容器回 4xx：路径越界、文件不存在、命令太长、沙盒正忙）
 *       是<b>这条指令</b>的问题——把容器的 {@code detail} 原样喂回去让模型自己改；
 *       {@code retryable=true}（正忙）时说透"退避后原样重发"，别让模型去改写一条本来就对的指令。</li>
 *   <li>{@link SandboxUnavailableException} 是这个沙箱的问题——只<b>上报、不重建</b>：
 *       一个 404 完全可能来自 RBAC 没给 {@code pods/proxy}（表现成"每个沙箱都死了"），
 *       认定"这个 Pod 真没了"由回收器对账（spec §3.3），执行路径上重建是越权。
 *       其中 {@code LIFECYCLE_REFUSAL}（镜像架构准入、资源池、并发占位、行被改走）是
 *       "配置/稍后再来"，措辞里必须说清楚，别让模型以为集群坏了。</li>
 * </ul>
 *
 * <p><b>没有 acquire/release 工具</b>：1:1 之后沙盒就是"这个 Agent 的执行环境"，
 * 起停由服务端在任务边界做。让模型管资源生命周期，它一定会忘记释放。
 *
 * <p>截断一律摆上台面：{@code truncated} 是"这段输出是不是全文"的唯一权威，
 * 相关正文里再补一句 {@code note} 说清它只是前一段——模型读的是话，不是位运算。
 */
@Slf4j
public class SandboxTools {

    /** exec 输出被截断时的说明；json 字段名收在正文里，措辞改动不必动别处。 */
    private static final String EXEC_TRUNCATED_NOTE =
        "stdout/stderr 已被截断：这里只是各自的前一段，不是完整输出。要全部内容请把输出重定向到文件，"
            + "再用 sandbox_read_file 分段读。";

    /** 读文件被截断时的说明。报 size 没有意义：容器侧的 size 是产出字节数，不是文件长度。 */
    private static final String READ_TRUNCATED_NOTE =
        "内容已被截断：文件超过单次读取上限，content 只是开头一段，不是全文。";

    /** 目录条目被截断时的说明。 */
    private static final String LIST_TRUNCATED_NOTE =
        "列表已被截断：条目数超过上限，这里只是前一段，目录里还有没列出来的。";

    /** 起停与执行的入口，同一个 bean 给所有任务共用。 */
    private final SandboxLifecycle lifecycle;

    /** 本次调用的归属，构造进来——模型传不进来也伪造不了。 */
    private final SandboxCallContext context;

    /** 本 Agent 可见的工具名。不在这一列里的调用一律 TOOL_NOT_REGISTERED。 */
    private final List<String> toolNames;

    /**
     * 本轮取到的沙盒行：首次工具调用才 acquire，之后整轮复用同一行（Ruling 61）。
     * 每个任务一个 SandboxTools 实例，这个字段就属于这一轮，不跨任务也不被别的实例看到。
     *
     * <p>volatile + 同步块的双重检查（Ruling 64）：框架默认会把 concurrencySafe 的读工具并排跑，
     * 缓存的正确性不许依赖调用方的 Toolkit 配置（工厂建的 Toolkit 已串行，这里是兜底）。
     */
    private volatile Sandbox sandbox;

    /**
     * 本轮 acquire 失败过的那一条（Ruling 64 的 adopted minor）：首次失败就记住，
     * 后续调用复用同一条失败、不再试 acquire——一次瞬时失败后重试成功，等于在轮中悄悄重建了 Pod。
     */
    private volatile SandboxUnavailableException acquireFailure;

    public SandboxTools(SandboxLifecycle lifecycle, SandboxCallContext context, List<String> toolNames) {
        this.lifecycle = lifecycle;
        this.context = context;
        this.toolNames = toolNames;
    }

    /**
     * 在工作目录里跑一段 shell。
     *
     * @param command        要执行的 shell 脚本（bash -lc）
     * @param timeoutSeconds 可选超时秒数；生命周期按配置上限钳制，null 用默认
     * @return JSON 字符串：{@code {ok, exit_code, stdout, stderr, truncated[, note]}}
     *         或 {@code {ok:false, reason, detail}}
     */
    @Tool(name = "sandbox_exec", readOnly = false, concurrencySafe = false,
        description = "在这个智能体的沙盒里执行一段 shell。返回 exit_code、stdout、stderr。"
            + "装包用 pip3 install / npm install（允许出网）。工作目录是 /workspace，跨调用状态保留。")
    public String exec(@ToolParam(name = "command", required = true,
        description = "一段 shell 脚本，例如 python3 -c 'print(6*7)'") String command,
        @ToolParam(name = "timeout_seconds", required = false,
            // 不写死数字：默认与上限都是服务端旋钮 palink.sandbox.exec-timeout-seconds 决定的，
            // 抄一个 60 进来，旋钮一调这句话就当着模型的面撒谎
            description = "超时秒数；省略用服务端配置的默认值，给得比配置上限大也会被钳到上限") Integer timeoutSeconds) {
        return guard("sandbox_exec", () -> {
            Sandbox sandbox = sandbox("sandbox_exec");
            ExecResult result = lifecycle.exec(sandbox, command,
                timeoutSeconds == null ? null : timeoutSeconds.longValue());
            JSONObject json = new JSONObject()
                .set("ok", true)
                .set("exit_code", result.exitCode())
                .set("stdout", result.stdout())
                .set("stderr", result.stderr())
                .set("truncated", result.truncated());
            if (result.truncated()) {
                json.set("note", EXEC_TRUNCATED_NOTE);
            }
            return json;
        });
    }

    /**
     * 往工作目录写一个文本文件（覆盖写）。
     *
     * @param path    工作目录内的相对路径
     * @param content 文本内容
     * @return JSON 字符串：{@code {ok, path, bytes}}
     */
    @Tool(name = "sandbox_write_file", readOnly = false, concurrencySafe = false,
        description = "往沙盒的工作目录写一个文本文件（覆盖写，父目录自动建）。")
    public String writeFile(@ToolParam(name = "path", required = true,
        description = "相对路径，例如 src/main.py；不允许越出工作目录") String path,
        @ToolParam(name = "content", required = true, description = "文件内容") String content) {
        return guard("sandbox_write_file", () -> {
            lifecycle.writeFile(sandbox("sandbox_write_file"), path, content);
            // 报"字节"就要真是字节：String.length() 对 CJK 数的是 UTF-16 码元，写出去会平白少一半
            return new JSONObject().set("ok", true).set("path", path)
                .set("bytes", content.getBytes(StandardCharsets.UTF_8).length);
        });
    }

    /**
     * 读工作目录里的一个文本文件。
     *
     * <p>故意不报 size：容器侧 {@code /files/read} 的 size 是"这次产出多少字节"而不是文件长度
     * （Task 11 ⑤），报出来必然被模型读成"文件大小"。判断全文只有 {@code truncated} 一个权威。
     *
     * @param path 相对路径
     * @return JSON 字符串：{@code {ok, path, content, truncated[, note]}}
     */
    @Tool(name = "sandbox_read_file", readOnly = true, concurrencySafe = true,
        description = "读沙盒工作目录里的一个文本文件。长内容会被截断。")
    public String readFile(@ToolParam(name = "path", required = true,
        description = "相对路径，例如 src/main.py") String path) {
        return guard("sandbox_read_file", () -> {
            FileContent file = lifecycle.readFile(sandbox("sandbox_read_file"), path);
            JSONObject json = new JSONObject().set("ok", true).set("path", path)
                .set("content", file.content()).set("truncated", file.truncated());
            if (file.truncated()) {
                json.set("note", READ_TRUNCATED_NOTE);
            }
            return json;
        });
    }

    /**
     * 列工作目录里某个目录下的条目。
     *
     * @param path 目录，"." 表示工作目录
     * @return JSON 字符串：{@code {ok, path, entries:[{name,dir,size}], truncated[, note]}}
     */
    @Tool(name = "sandbox_list_files", readOnly = true, concurrencySafe = true,
        description = "列沙盒工作目录里某个目录下的条目。")
    public String listFiles(@ToolParam(name = "path", required = false,
        description = "相对目录，默认 .") String path) {
        return guard("sandbox_list_files", () -> {
            String dir = path == null ? "." : path;
            FileListing listing = lifecycle.listFiles(sandbox("sandbox_list_files"), dir);
            JSONObject json = new JSONObject().set("ok", true).set("path", dir)
                .set("entries", listing.entries().stream()
                    .map(entry -> new JSONObject().set("name", entry.name())
                        .set("dir", entry.dir()).set("size", entry.size()))
                    .toList())
                .set("truncated", listing.truncated());
            if (listing.truncated()) {
                json.set("note", LIST_TRUNCATED_NOTE);
            }
            return json;
        });
    }

    /**
     * 取本 Agent 的沙盒：<b>首次工具调用才 acquire</b>，之后整轮复用缓存的同一行（Ruling 61）。
     *
     * <p>不逐调用 acquire 有两个理由：一是调用次数会随模型行为无上界；二是行被回收器收走后，
     * 下一次调用会拿着"同一个任务、同一个会话"的上下文悄悄重建一个 Pod——
     * 与生命周期那一层"Task 15 会拿着这一行跨调用继续用"的契约相悖。缓存之后，
     * "这一轮没沙盒了"仍由 {@link #guard} 如实报成沙盒级失败喂回模型（只上报、不重建），
     * 重建留给下一个任务。
     *
     * <p>缓存本身用 volatile + 同步块做双重检查（Ruling 64）：读工具是 {@code concurrencySafe}，
     * 框架默认会把一轮里的多条读并排跑，无保护的 check-then-set 会让它们各 acquire 一次。
     * 失败的 acquire 同样缓存（{@code LIFECYCLE_REFUSAL} 多半是"稍后再来"，
     * 轮中重试成功同样会重建 Pod），整轮复用同一条失败。
     *
     * <p>负缓存的那条失败只在<b>缓存那一刻</b>记一次日志（{@link #logUnavailable}）：整轮里每次工具调用
     * 都会复用同一条失败，日志跟着每次调用重刷就是"模型每调一次工具来一行 WARN"（复核的 minor）。
     *
     * @param toolName 是哪个工具触发的 acquire（日志里点名用；四个工具的调用点各自传自己的字面名）
     * @return 沙盒行
     * @throws SandboxUnavailableException 首次 acquire 失败的那一条，之后每次原样复用
     */
    private Sandbox sandbox(String toolName) {
        Sandbox cached = sandbox;
        if (cached != null) {
            return cached;
        }
        SandboxUnavailableException refused = acquireFailure;
        if (refused != null) {
            throw refused;      // 复用路径静默：那一行日志已在缓存那一刻记过（logUnavailable）
        }
        synchronized (this) {
            if (sandbox != null) {
                return sandbox;
            }
            if (acquireFailure != null) {
                throw acquireFailure;
            }
            try {
                sandbox = lifecycle.acquire(context.agentId(), context.userId(), context.taskId());
            }
            catch (SandboxUnavailableException ex) {
                acquireFailure = ex;
                // 负缓存的账只在这里结一次：之后每一次复用都不再经过本行
                logUnavailable(toolName, ex);
                throw ex;
            }
            return sandbox;
        }
    }

    /**
     * 统一收口：白名单挡住的调用、拿不到沙盒、网关异常，全部转成结构化失败。
     *
     * @param toolName 工具名，用于查白名单与写日志
     * @param call     真正的动作
     * @return JSON 字符串
     */
    private String guard(String toolName, Supplier<JSONObject> call) {
        if (!toolNames.contains(toolName)) {
            log.warn("工具 {} 不在本智能体的可见列里（agent={}），模型不该看到它", toolName, context.agentId());
            return JSONUtil.toJsonStr(new JSONObject().set("ok", false)
                .set("reason", "TOOL_NOT_REGISTERED").set("detail", toolName + " 对本智能体不可见"));
        }
        try {
            return JSONUtil.toJsonStr(call.get());
        }
        catch (SandboxFailureException ex) {
            return JSONUtil.toJsonStr(failure(toolName, ex));
        }
        catch (RuntimeException ex) {
            log.warn("沙盒工具执行异常 tool={} agent={}", toolName, context.agentId(), ex);
            return JSONUtil.toJsonStr(new JSONObject().set("ok", false)
                .set("reason", "TOOL_ERROR").set("detail", ex.getClass().getSimpleName() + ": " + ex.getMessage()));
        }
    }

    /**
     * 一次沙箱失败翻成模型面的结构化 JSON（spec §5）。
     *
     * <p>分档只看 {@code reason()}，不看消息：字串会随措辞变，编码不会。
     *
     * <p>日志：缓存的那一条 acquire 失败（{@code acquireFailure}）跳过这一处的 {@link #logUnavailable}
     * ——它在 {@link #sandbox(String)} 缓存那一刻已经记过一次，整轮里每次工具调用都复用同一条失败，
     * 再记就是"模型每调一次工具刷一行 WARN"。一次性的失败（执行途中的 5xx 等）照常每次记。
     *
     * @param toolName 哪条工具
     * @param ex       沙箱失败（两档的共同父类）
     * @return {@code {ok:false, reason, detail[, retryable]}}
     */
    private JSONObject failure(String toolName, SandboxFailureException ex) {
        // instanceof 而不是强转：理由位只由 SandboxInstructionException 硬编码产生，今天不会错档，
        // 但错的那天 CCE 会从 catch 体内抛出（同级 catch 接不住）——那正是这一层绝不许发生的事。
        // 档位对不上的那一行按沙箱级只上报处理（下面那条兜底），不猜。
        if (ex.reason() == SandboxFailureException.Reason.INSTRUCTION_REJECTED
            && ex instanceof SandboxInstructionException instruction) {
            log.debug("沙盒拒绝了这条指令 tool={} agent={} status={} retryable={}", toolName,
                context.agentId(), instruction.status(), instruction.retryable());
            JSONObject json = new JSONObject().set("ok", false)
                .set("reason", "INSTRUCTION_REJECTED")
                .set("detail", instruction.detail())
                .set("retryable", instruction.retryable());
            if (instruction.retryable()) {
                // 忙不是指令的错：说透"等它跑完、原样重发"，否则模型会去改写一条本来就对的指令
                json.set("detail", "沙盒正忙（资源占用，不是你的指令的问题）：" + instruction.detail()
                    + "。等它跑完，把这条指令原样重发一次，不要改写指令。");
            }
            return json;
        }
        if (ex != acquireFailure) {
            logUnavailable(toolName, ex);
        }
        if (ex.reason() == SandboxFailureException.Reason.LIFECYCLE_REFUSAL) {
            // 这一档是"配置/稍后再来"（资源池没余量、镜像架构准入、并发占位、行被并发改走），
            // 不是集群坏了：模型侧的措辞要指向"等一等/换做法"，运维侧的日志要点出这是配置面
            return new JSONObject().set("ok", false).set("reason", "SANDBOX_UNAVAILABLE")
                .set("detail", ex.getMessage()
                    + "（这不是你的指令的问题，是沙盒环境暂时起不来：稍后再试，或者换一种不依赖沙盒的做法完成）");
        }
        // 沙箱级（5xx/传输/响应失配…）：只上报、不重建——"Pod 真没了"由回收器对账认定（spec §3.3）
        return new JSONObject().set("ok", false)
            .set("reason", "SANDBOX_UNAVAILABLE").set("detail", ex.getMessage());
    }

    /**
     * 沙箱失败的日志口径：生命周期拒绝与其余沙箱级各说各的（措辞见下）。
     *
     * @param toolName 哪条工具触发的
     * @param ex       沙箱失败
     */
    private void logUnavailable(String toolName, SandboxFailureException ex) {
        if (ex.reason() == SandboxFailureException.Reason.LIFECYCLE_REFUSAL) {
            log.warn("沙盒暂时起不来（生命周期拒绝：配置/稍后再来，不是集群故障）tool={} agent={} detail={}",
                toolName, context.agentId(), ex.getMessage());
            return;
        }
        log.warn("沙箱不可用（只上报，不重建）tool={} agent={} reason={} status={}", toolName,
            context.agentId(), ex.reason(), ex.httpStatus(), ex);
    }
}
