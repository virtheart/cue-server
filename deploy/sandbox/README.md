# 沙箱 DEV 镜像（`palink-sandbox-dev`）

一个 headless 的开发容器：Python 3.12 + Node 22 + 常用编译链，无桌面、无浏览器。
容器里跑 `agent.py`（标准库 `http.server`，监听 8000），Java 侧（Task 12）通过
Kubernetes API server 的 pod-proxy 打这四个 POST 与一个 `/healthz`。

> **这份文件是唯一的持久记录**：`.superpowers/sdd/` 下的 brief 与任务报告都被 gitignore 了，
> 任务做完就没人再打开。接口的形状、错误分档、镜像配方，只要 Task 12/13 要依赖，就得写在这里。

## 接口（Task 12 按这个名字与形状编码，改动要同步）

| 路径 | 入参 | 返回 |
| --- | --- | --- |
| `GET /healthz` | — | `{"ok":true,"python":"3.12.15","node":"22.14.0"}` |
| `POST /exec` | `{"command","timeout_seconds"}` | `{"exit_code","stdout","stderr","truncated"}` |
| `POST /files/read` | `{"path"}` | `{"ok","content","size","truncated"}` |
| `POST /files/write` | `{"path","content"}` | `{"ok","size"}` |
| `POST /files/list` | `{"path"}` | `{"ok","entries":[{"name","dir","size"}],"truncated"}` |

- 工作目录固定 `/workspace`，`path` 相对它；`..` 或绝对路径越出的一律 **400**（1 Agent = 1 个沙箱、
  跨任务复用，能读到 `/workspace` 外就等于没有隔离）。
- **文件 API 不改字节**：读写都是 `newline=""`，`\r\n` 原样保留、落单的 `\r` 不当换行；
  `size` 报的是**本次实际产出的 UTF-8 字节数**（文本文件里它等于文件字节数；二进制里有非法字节序列
  被 `U+FFFD` 顶替时，以产出的为准；被截断时它就是截断后那段的字节数，配合 `truncated:true` 读）。
  上一版按默认 universal newlines 读，40,960 随机字节回读成 `size=38777`（评审实测）/`size=38890`
  （本轮在同一份输入长度上复现，随机样本不同）；CRLF 文件每行丢一个字符——那时 `size`
  既不是文件字节数也不是内容字节数，照着它写回去就是数据损坏。
  读侧保留 `errors="replace"`：读二进制不会让请求失败，非法序列换成 `U+FFFD`。
- **`stdout`/`stderr`/`content` 各按字节截断 64 KiB**（`agent.py` 的 `STDOUT_LIMIT`）。这个数字与 Java 侧
  `palink.sandbox.stdout-limit-bytes`（`SandboxProperties.stdoutLimitBytes`）**同值但各自持有**：
  容器侧常量随镜像走，Java 侧只是自己的预期值，不做配置下传，改任何一侧都要同步另一侧。
  上一版 `clip()` 数的是码点，一条全中文 stdout 实测在线路上是 393,279 字节，而三处都写着字节。
  三点边界要说清：① 切点若落在 UTF-8 续字节上会往前退到字符边界，不会劈开一个汉字；
  ② `/exec` 的超时标记在截断**之后**追加，所以 `stderr` 可能比 64 KiB 多出那几十字节；
  ③ JSON 响应体对非 ASCII 做 `\uXXXX` 转义（`ensure_ascii` 保持默认），**响应体字节数**比字段值更大——
  实测一条 65,535 字节的汉字 stdout，响应体 131,133 字节（`\u6c49` 每字符 6 字节）。
  要卡网络体积请 Task 12 自己再限一层，别把"字段 ≤ 64 KiB"当成线路预算。
- `timeout_seconds`：缺省 / 空 / `<= 0` → **60**（`DEFAULT_TIMEOUT`；上一版 `or 60` 让显式 `0` 变成 60、
  让负数变成秒杀），超过 **600**（`MAX_TIMEOUT`）按 600 走，非数字或 `inf` → 400。
- `timeout_seconds` 到点 → `exit_code:124`，带回已产生的部分输出，stderr 末尾追加超时标记。
  超时杀的是**整个进程组**（`start_new_session=True` + `os.killpg(..., SIGKILL)`）：只杀 bash 的话，
  命令自己 fork 的后台进程（`&`、npm/pip 的包装）会继续活在那个 Pod 里，抢的正是下面这把锁要保护的
  环境。极端情况（漏网进程自己 `setsid` 过又攥着管道）会给收尾 5 秒（`KILL_GRACE_SECONDS`），
  拿不到就用第一次超时异常里已攒到的部分输出，响应不会跟着卡死。
- `/exec` 内部串行（一把 `threading.Lock`）：并行跑会让 pip 与 npm 抢同一个环境。
  **排队有上限**：最多等 5 秒（`BUSY_WAIT_SECONDS`），等不到就 **400 + `{"ok":false,"detail":"sandbox busy","code":"busy"}`**。
  上一版无上限排队：两个 60 s 的 exec 会让网关在自己的 `execTimeout + 10 s` 上先超时，
  而 agent 之后照样回 200——wedged 队列必须当场可见，不能转成客户端超时。Task 12 收到
  `sandbox busy` 应当退避重试（或排队），不是判定沙箱不可用。
  `code` 是 Task 11 复核之后**追加**的机器可读位（`detail` 照旧留着）：网关先认 `code:"busy"`，
  没有这一位的老镜像退回字串匹配，所以两边不必同版本发布。
- `/files/list` 超过 2000 条（`ENTRY_LIMIT`）时 `truncated:true`（上一版静默截断、不吭声）；
  列表里某个名字被并发的 `/exec` 刚好删掉时，那一条跳过、其余照常返回——一个竞态不许把整份列表变成 500。
- `/healthz`：`python` 取解释器自己（`platform.python_version()`，不是 ENV 声明值——上一版 echo 的
  `PYTHON_VERSION` 其实是基础镜像导出的，Dockerfile 里再覆盖成一个更粗的 `3.12` 就永远对不上真跑的补丁号）；
  `node` 是镜像声明的版本，且**只有启动时 `node` 真在 PATH 上才报**，看不见就是空串（实测把 `PATH` 换成
  `/nonexistent` 起的容器：修复版给 `"node": ""`，上一版照样给 `"22.14.0"`）。
  每请求不起子进程（探针自己不该变成负载）；"二进制真能跑"由 Dockerfile 在构建时 assert
  （见下节），所以 `/healthz` 报的是**构建期已验证过、启动期看得见**的声明值。`ok` 只代表 agent 能答话，
  Task 12 若要把"Node 就绪"当条件，判断 `node` 字段非空即可。

## 错误分档（Task 12 的映射规则写在这里；那份代码在 Java 侧，规则在容器侧）

| 状况 | agent 返回 | Task 12 该怎么读 |
| --- | --- | --- |
| `command`/`content`/`timeout_seconds` 不合法、入参不是 JSON 对象、路径越界 | **400** `{"ok":false,"detail":"…"}` | 工具级：`detail` 当消息喂回模型；别重建 Pod |
| 文件不存在 / 目标是个目录 / 权限不够（`FileNotFoundError`、`IsADirectoryError`、`NotADirectoryError`、`PermissionError`） | **400** | 同上：一次普通的 `cat` 未命中**不是**"沙箱死了" |
| 命令太长装不进 `execve`（`E2BIG`，Linux 单个参数 ~128 KiB）、路径太长（`ENAMETOOLONG`）、符号链接成环（`ELOOP`） | **400** | 同上：换一条短点的命令是模型的事 |
| 串行锁 5 秒内排不到 | **400** `{"ok":false,"detail":"sandbox busy","code":"busy"}` | 工具级且**可重试**：`SandboxInstructionException(retryable=true)`，退避再发一次；同一个沙箱一次只跑一件事 |
| 请求体长度不对（坏 `Content-Length` / 负数）/ 用了 `Transfer-Encoding: chunked` | **400** / **411**，并关连接 | 调用姿势错了；不是沙箱故障 |
| 命令本身跑失败（`exit_code != 0`） | **200** + `exit_code` | 正常结果，不是 HTTP 错误 |
| 其它异常（镜像里缺二进制、磁盘/内核层面的故障） | **500** `{"ok":false,"detail":"类型: 原因"}` | 沙箱级：`SandboxUnavailableException`。执行途中遇到它就**上报、不重建**（Task 15 把它转成结构化失败喂回模型并停这一轮）；重建 Pod 要等对账（Task 14）证明那个 Pod 真的不在之后——一个 5xx/404 同样可能来自 RBAC 没给 `pods/proxy`，当场重建等于把"每个沙箱都起不来"放大成反复建 Pod |
| `Popen` 起不来：`/bin/bash`（或 `/workspace`）不在镜像里 | **500**（同上） | 沙箱级。文件路由上的 `FileNotFoundError` 是 400（"那个文件不存在"），`/exec` 里的是 500（"这个容器缺二进制"）——同一个 errno，两个档，别并到 4xx 那一堆里去 |
| 连不上 / 读超时 / 响应不是 JSON | —（没有 HTTP 语义） | 沙箱级，同上 |

一句话：**4xx = 这条指令的问题（tool-level message），5xx 与 I/O 失败 = 这个沙箱的问题**。
上一版把"读一个不存在的文件""一条 200 KiB 的命令"都放在 500 上，而网关把任何非 2xx 一律读成
`SandboxUnavailableException`——于是模型少打一个字符就变成"重建 Pod"。
Task 12 落地后确实是两档：4xx 且响应体是这里的形状 → `SandboxInstructionException`（带 `status`/`detail`/
`retryable`），其余（5xx、连不上、响应不是 JSON、**API Server 自己回的 4xx**——`{"kind":"Status",…}`，
比如 Pod 已被驱逐）→ `SandboxUnavailableException`。

## Task 12 已经定下来的传输面事实（改接口前先看这段）

- **路径形状**：`/api/v1/namespaces/{ns}/pods/{pod}:{port}/proxy{agentPath}`，由
  `Fabric8SandboxGateway.proxyPath` 单独成函数并对着字面断言。
- **必须拼成绝对地址**：`client.getHttpClient().newHttpRequestBuilder().uri(String)` 在 fabric8 7.8.0
  的 Vert.x 后端**不认相对路径**，`/api/v1/...` 会在 `sendAsync` 里抛
  `java.net.MalformedURLException: no protocol`。所以发出去的是 `getMasterUrl() + 上面那条路径`。
- **凭据不用手工加**：同一条 proxy 路径的四条实测（2026-10-08，orbstack 单节点，
  `kubectl get --raw` 与 Java 各自跑过）：无凭据 → 401；kubeconfig 的客户端证书 → 200；
  仅 bearer token（一个没有 `pods/proxy` 权限的 ServiceAccount）→ 403 且消息里点名那个 SA；
  无凭据 + 手工 `Authorization` 头 → 403（同上）。第三条是判决性的：请求里一个头都没加，
  API Server 仍把调用者认成了那个 SA —— token 是 fabric8 在客户端层加的，证书在 TLS 层，
  两者都与路径无关。**因此网关不显式加 `Authorization`，也不退回 `exec()`/port-forward。**
  （做负对照时要关掉 fabric8 的 autoConfigure：`-Dkubernetes.disable.autoConfig=true`，
  否则它会自己去读 `~/.kube/config` 把凭据补齐，"匿名客户端"就不匿名了。）
- **宿主直连 Pod IP 在这台机器上其实是通的**（`curl http://192.168.194.10:8000/healthz` → 200），
  计划里"Pod 网段不可路由"那句在 OrbStack 上不成立；仍走 proxy 的真实理由是
  ①不假设集群拓扑、②凭据只有一份、③`/exec` 本身没有鉴权，把它收在 API Server 一侧才是边界。
- **线路体积由网关再限一层**（本镜像只保证**字段值** ≤ 64 KiB）：请求体 > 4 MiB 就地按工具级拒绝
  （`/files/write` 容器侧本来没有入参上限），响应体 > 8 MiB 按沙箱级拒绝（说明镜像里的截断口径
  与这份代码不是同一版本），`stdout`/`stderr` 进 `ExecResult` 前再按 `stdout-limit-bytes` 按字节切一次
  并把 `truncated` 置上。响应体那一档是**探测器不是限流器**：`sendAsync(.., String.class)` 已经把整个
  body 缓冲成 String 才轮到数字节，所以没有再按 `Content-Length` 提前拦（要真在物化之前拦得换
  `InputStream` 分支，那是另一件事，收益也只是把同一句结论说得更早）。
- **执行通道零重试**：fabric8 的 HTTP 层默认会重发 429 / 5xx / 任何 IOException（默认 10 次、
  起始 100 ms 指数退避），对 `/exec` 就是"模型写的那条命令最多跑 11 遍"。所以打 agent 的那条通道
  是从集群客户端 `newBuilder()` 派生出来的、挂 `RequestConfig(requestRetryBackoffLimit = 0)` 标签的客户端
  （注意 **0 才是永不重试，-1 是无限**）。派生只换标签：连接池与全部拦截器（凭据、impersonation、
  token 刷新）都跟着父客户端走，凭据形状与上面四条实测一致。K8s 的 DSL 那一侧仍旧重试——
  GET/watch 重发是无害的，这一层只掐执行面。超时那一路另外 `future.cancel(true)`，
  免得我们判死沙箱之后后台还在往同一个容器里发。
  这一条由 `AgentChannelRetryTest` 用真 vertx 客户端打真本地服务器钉住：同一个 500，
  零重试那份收到 **1** 次请求，限 3 次那份收到 **4** 次。
- **`truncated` 是网关对外承诺的一部分**（不只是 `/exec`）：`readFile` 返回 `(content, truncated)`、
  `listFiles` 返回 `(entries, truncated)`，容器侧这两位在旧签名里被丢掉了，Task 15 就分不清
  "文件就这样"和"只给到 64 KiB"、"目录就这几条"和"第 2000 条之后还有"。
- **2xx 也要过形状校验**：`post()` 返回的是已经校验过的 JSON 对象。200 而 body 不是 JSON 对象
  （HTML 错误页、纯数组）、是 `{"kind":"Status",…}`、少了这条路径该有的键（`exit_code`/`content`/
  `entries`）、或 `entries` 里混了非对象，一律**沙箱级**（`BAD_ENVELOPE` / `API_SERVER_STATUS`）。
  旧写法里最后这几种会逃成 `JSONException`／`ClassCastException`（两档都不是），最坏的一种是
  200 配 K8s 的 Status 解成 `exit_code=-1`——看上去就是一次"跑了但没输出"的成功执行。
- **`timeout_seconds` 由网关夹到 `[1, 600]`**：容器侧把 `<=0` 读成"没说"并补 60，而 HTTP 侧只等
  `timeout + 10`，所以传 0 会成"容器 60 秒、客户端 10 秒"那种倒挂；超过 600 容器不照做，
  本侧等待还会跟着溢出。夹完的两个数字都由同一个值推出来。
- **就绪判据**：Pod ready **且** `/healthz` 的 `python` 与 `node` 两个字段都非空。
  `ok` 只代表进程能答话，不代表档位承诺的运行时看得见。ready 之后那段窗口按**墙上时间**轮询
  （截止时刻），不再按轮数乘上每轮自己的 HTTP 等待。`SandboxGateway.waitReady(timeoutSeconds)`
  承诺的只是"等 Pod **ready** 不超过这么多秒"，**不是**一次 STARTING 的最坏墙上时间：
  ready 之后还有收敛窗口（`HEALTHZ_WINDOW_SECONDS` 默认 15 秒）与窗口里最后一轮在途请求
  （`HEALTHZ_WAIT_SECONDS` 默认 5 秒）。所以 Task 13 的 STARTING 预算按
  `timeoutSeconds + 那两段之和`（默认 ≈ +20 秒）算，不按配置值本身算——`startingBudgetSeconds()`
  与回收器的"卡死阈值"都由这个数派生，网关调窗口时它们跟着动。
- **失败两档有共同父类** `SandboxFailureException`：只想知道"沙箱出事了"时 catch 那一个类型就够。
  两档都带结构化的 `reason()` 与 `httpStatus()`，所以"RBAC 没配（`API_SERVER_STATUS`+403）"、
  "Pod 被驱逐（`API_SERVER_STATUS`+404）"、"连不上（`TRANSPORT_FAILURE`，无状态码）"三种处置方式
  不同的情况在调用方是判断字段，不用匹配消息字串。沙箱级的消息一律带集群与 Pod 的身份并记一次日志。

## 兜底回收器（Task 14，运维面）

Agent 的轮询线程崩了不会走 `finally`，`SandboxReaper.sweep()` 是唯一防线：四类目标，各自的判据与终态：

| 目标 | 判据 | 收成 | 备注 |
| --- | --- | --- | --- |
| 正在停 | `state = RELEASING` | `RELEASED` | **每一轮即收**，不看 `expires_at`（`release()` 半途崩掉、或建 Pod 结果未知那一档留下的行，TTL 是 1800 秒，按 TTL 等等于白卡半小时）。行里原有的 `stop_reason` 留住，只追加"兜底回收：…" |
| 对账（丢失） | 账上 `RUNNING`，集群里我们的 Pod 没了 | `LOST` | "没了"的三条判据：查不到同名 Pod / `pod_uid` 不同（同名重建）/ phase 是 `Failed` 或 `Succeeded`——被驱逐与 OOMKilled 的 Pod 对象**仍然存在**，只看"在不在"永远收不掉 |
| 过期 | `expires_at` 已过 | `LOST` | 每次工具调用都会顺延 `expires_at`，"没被续期"就是"没人再用了"的唯一可见证据 |
| 卡住 | `RESERVED/STARTING` 且 `create_time` 早于阈值 | `FAILED` | 阈值 = **2 ×** 一次建立的最坏墙上时间（默认 ≈ 2×140=280 秒）；第二份盖的是 `createPod` 自己的墙上时间（镜像排队、API 往返），它不在 `waitReady` 预算里 |

- **间隔**：`palink.sandbox.reaper-interval-ms`（`application.yaml`），环境变量
  **`SANDBOX_REAPER_INTERVAL_MS`**，默认 **60000**（毫秒）。首轮与两轮之间共用这一个旋钮
  （与领取轮询是两个独立的键）；门控测试把首轮推到一小时，让上下文测试里的调度器停摆。
- **`LOST` 到底说明什么**：账上活着、而集群里查无此 Pod（或 phase 已是 `Failed`/`Succeeded`）——
  节点驱逐、OOMKilled、Pod 被人手删都走这一类；它不是"超时"，超时会有 `stop_reason` 写着"超时未回收"。
  进 `LOST` 之后没有任何东西能再把那个容器对上号，所以例外路径宁可多等一轮也不误判（见下）。
- **删前重读**：扫描交出的是一份旧快照；删 Pod 之前按 id 重读那一行，`state` 或 `expires_at`
  与快照不一致（扫描之后被顺延/救活/改走）就本轮整个不碰它——宁可多等一轮，也不删一条还活着、
  正在被人用的沙盒（Ruling 57；残余的 TOCTOU 窗口只在类注释里说清）。
- **删不掉也收口**：账本才是分配器——留一条非终态行会把这个 Agent 的 1:1 额度永久卡住，
  比留一个孤儿容器严重；漏掉的容器由 Pod 自己的 `activeDeadlineSeconds`（档位的 1800 秒）收。
  集群行整个读不到时这一行只记账本不碰集群（对账不判丢失、RELEASING 本轮不收）。
- **RBAC**：这一面用的集群凭据（kubeconfig）至少要有 `pods` 的 **create/get/watch/delete**
  （建、等就绪、对账、删；回收器只用得到其中 get/delete 那一半）、**`pods/proxy`**
  （`/exec`、文件、`/healthz` 全从 pod-proxy 走）与 **`pods/log`**（建失败原因里那段日志尾部）。
  缺 `pods/proxy` 的表现是"所有沙箱都死了"，唯一线索是网关日志里点名的那个集群。

## 工具白名单：`cue_agent.tools_allow` / `tools_deny`（Task 15，运维面）

这两列是沙盒工具可见性的唯一开关（四个工具名：`sandbox_exec`、`sandbox_read_file`、
`sandbox_write_file`、`sandbox_list_files`，逗号分隔），口径三条：

- **空 / NULL = 不限制**（不是"一个都不许"）：今天所有已建 Agent 的两列都空着，口径一反就当场失去沙盒。
- **`tools_deny` 压过 `tools_allow`**：进了黑名单的名字，白名单里再写也不放行。
- **比对忽略大小写与前后空格**（这两列是人手写进库的），`SANDBOX_EXEC` 与 ` sandbox_exec ` 都算数。

判定在 `AgentToolPolicy`（纯函数）；白名单外的工具在装配 Toolkit 时就被摘掉，模型根本看不见。
改这两列不用重启：下一个任务取 Agent 行时生效。

## 镜像构建的校验（不是运行时校验）

- Node 包按官方 `SHASUMS256.txt` 校验 sha256（实测 `https://nodejs.org/dist/v22.14.0/SHASUMS256.txt`
  返回 200），对不上就构建失败。
- `TARGETARCH` 为空即失败：legacy docker builder 不注入它，上一版会**静默**给 arm64 挑 x64 的包。
  只接受 `amd64` / `arm64`。
- 构建层里 `node -v`、`npm -v`、`python3 -V`、`pip -V` 都要真跑一遍，且 `node -v` 必须等于声明版本；
  装不上就不给它的镜像活着进 Pod 的机会。`/healthz` 因此可以只报声明值 + 启动时的可见性，
  不再每请求去问一次二进制（那会把探针自己变成负载）。

## 可达性实测（2026-10-08，本机 arm64 + OrbStack）

- **Docker Hub 可达**：`registry-1.docker.io` 应答，`FROM python:3.12-slim` 直接构建成功；
  `docker manifest inspect -v python:3.12-slim` 的 index 里确实有 `linux/amd64` 与 `linux/arm64`
  两条（Task 10 的准入校验就是冲这两条去的）。
- **nodejs.org 可达**：tar.xz 与 `SHASUMS256.txt` 都拉得下来，Node 走官方发布而不是镜像。
- **deb.debian.org 可达**：`apt-get install` 那层正常装（bash、ca-certificates、curl、xz-utils、
  build-essential、git）。`pipx` 已删——镜像里没有任何地方用它，它却拖进一整棵 Python 依赖树；
  `bash` 保留（slim 里本来就有，写出来只是给人看，是个 no-op）。
- 出网受限的环境只改一行：`FROM dockerproxy.net/library/python:3.12-slim`，其余不动（Node 与 apt
  那两层要不要换源是另一件事，本镜像不预置）。
- 推送目标 `swr.cn-north-4.myhuaweicloud.com`：`/v2/` 实测返回 **401** = 服务在线且要凭据。
  凭据由他给，**不进仓库**（也不写进 Dockerfile、README 或任何测试参数）。

## 本地单架构调试（不需要推送）

```bash
cd deploy/sandbox
docker buildx use orbstack
docker buildx build --pull --platform linux/arm64 -t palink-sandbox-dev:local --load .
```

- **`--pull` 不是可选的**：不加它，构建吃的是本机镜像库里那个旧的 `python:3.12-slim`（实测同一台机器上
  连着两次构建，加了 `--pull` 的那次镜像里是 3.12.15，紧接着一次没加的又回到 3.12.14——
  `--pull` 把新解析到的层放进 BuildKit 缓存，但**不会移动本地 `python:3.12-slim` 这个 tag**）。
  想固定住就把 `FROM` 写成带 digest 的形式（见"推送"一节的 digest 表）。

- **这个构建会在本地留下一个约 945 MB 的 `palink-sandbox-dev:local`**（实测 `docker images` DISK USAGE 945 MB、
  CONTENT SIZE 223 MB；上一版带 `pipx` 时同法测得 995 MB，删掉它省了约 50 MB——含 build-essential 的 dev 档就这个量级），
  它不是临时产物：`SandboxProperties.image` 与 `application.yaml` 的默认值就是这个 tag，
  Task 12 的 `imagePullIfNotPresent` 路径**依赖它存在于本机**才起得来 Pod。k3s 节点本身就是 arm64，
  不推仓库也能跑 Task 12 之后的联调；清理镜像前请先想清楚这一点。
- 本地 tag 走 `--load` 时没带 `--provenance=false`，所以在 docker 镜像库里是一个带
  `{os:unknown,architecture:unknown}` 条目的 manifest list；`docker run` 正常挑 arm64。
  Task 10 的准入校验对无 registry 可读的本地 tag 一律给 UNVERIFIED（Ruling 37）。

## 多架构构建（spec §3.1 的硬要求）

```bash
docker buildx use palink-multi      # 没有就先建：docker buildx create --name palink-multi --driver docker-container --use
docker buildx build --platform linux/amd64,linux/arm64 \
    --provenance=false --sbom=false \
    -t palink-sandbox-dev:multi --output type=oci,dest=/tmp/sbx-multi.tar .
```

- **必须用 `palink-multi`（docker-container driver）**：OrbStack/docker driver 只能 `--load`
  单架构，导出 multi-platform 索引它做不到。
- **`--provenance=false --sbom=false` 是必须的**：buildx 默认往 index 里塞
  `platform:{os:unknown,architecture:unknown}` 的 attestation 条目。Task 10 的判据虽然会忽略它，
  但把这种条目推进生产仓库只是给以后挖坑。
- 验一下导出结果：顶层 `index.json` 恰好 1 个 manifest（指向 nested index），nested index 里恰好
  `linux/amd64` 与 `linux/arm64` 各一条，`os/architecture` 为 unknown 的条目数为 0：
  ```bash
  tar -xOf /tmp/sbx-multi.tar index.json | python3 -c "import sys,json;print(len(json.load(sys.stdin)['manifests']))"
  ```
- `docker buildx imagetools inspect` 能直接看各架构条目，但要先推到仓库。

## 推送

```bash
docker buildx use palink-multi
docker buildx build --platform linux/amd64,linux/arm64 --provenance=false --sbom=false \
    -t swr.cn-north-4.myhuaweicloud.com/virtheart/palink-sandbox-dev:<日期> --push .
```

命名空间用既有的 `virtheart`，tag 用日期；推上去之后记得把 `palink.sandbox.image` 指到这个引用，
并让 Task 10 的准入校验实跑一次（Ruling 37：SWR 要凭据，匿名读会落 UNVERIFIED）。

- **把基础镜像的 digest 记在这里**（`python:3.12-slim` 是浮动 tag，补丁号会漂；换源之后同一行 `FROM`
  解析到的甚至可能不是同一份文件系统）：
  | 解析来源 | 顶层 index digest | 里面的 Python |
  | --- | --- | --- |
  | `python:3.12-slim`（Docker Hub，2026-10-08 `docker buildx imagetools inspect` 现读） | `sha256:05cda9777409a9c3ffddd94a4c476b79f0769a0b4857f0c7ed9226b6800b0d6f` | 3.12.15 / Debian 13 trixie |
  | `dockerproxy.net/library/python:3.12-slim`（受限出网用的那个镜像站） | 同上 `sha256:05cda977…` | 3.12.15 |
  | 本机当天早些时候**缓存里**的 `python:3.12-slim`（没加 `--pull` 时构建吃的就是它） | `sha256:78387bc3881b8273120a12ebe6c1ab22b018ccc2c9adf565ae1ac9b536e184ea` | 3.12.14 |

  第三行就是"漂移长什么样"：同一天、同一个 `FROM` 行，加 `--pull` 前后差一个补丁号，
  而 `/healthz` 的 `python` 字段会跟着变（它是解释器自报的，不再由 Dockerfile 里那句
  `ENV PYTHON_VERSION` 决定——基础镜像自己导出的 `PYTHON_VERSION` 也比我们手写的准）。
  要可复现就把 `FROM` 写成 `python:3.12-slim@sha256:05cda977…`，推送前用
  `docker buildx build --pull` 再解析一次对照；不然某次"镜像没变但 Pod 里的库全变了"是查不出来的。

## 暴露面（这一层修不掉，写在明面上）

- `/exec` 在 `0.0.0.0:8000` 上**没有鉴权**：能连到这个端口的东西就能以 uid 1000 在容器里执行任意命令。
- 容器内的 uid 1000 读写**不是**安全边界——同一个容器里的任何进程都拿得到同一个 HOME、同一个
  `/workspace`。它只是为了让 pip/npm 有一个可写的家目录。
- 真正的边界是 Pod：网络策略（只允许 API server pod-proxy / 集群内网关访问）、
  `automountServiceAccountToken: false`、`securityContext`（runAsNonRoot、uid/gid 1000、
  `allowPrivilegeEscalation: false`、`capabilities: drop [ALL]`、resources 含 ephemeral-storage）。
  这几项 Task 12 已经落在 `PodSpecFactory` 上（本镜像不预设、也不假装它已经防住了；
  `readOnlyRootFilesystem` 与网络策略仍未做——前者会让 `pip install` 直接失败，是要连工作目录设计一起定的事）。
