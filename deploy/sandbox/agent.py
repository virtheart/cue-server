#!/usr/bin/env python3
"""沙箱容器里的执行面：四个 POST 加一个 /healthz。

只做四件事——执行命令、读文件、写文件、列目录——语义上必须做的那几件
（限时、截断 stdout、拿退出码、路径不许越出 /workspace）在这里做，
Java 侧不再重复实现一遍。

不用第三方框架是刻意的：镜像里装 FastAPI/uvicorn 会让"pip 能不能用"这件事
变成沙箱起不起来的前置条件，而标准库 http.server 足够，且镜像不用多一层依赖。

四条纪律（都是评审实测逼出来的，改动前要一起验）：
1. 文件 API 不许改字节：读写都要 newline=""，size 报的是"实际产出的字节数"。
2. 限流单位是字节：STDOUT_LIMIT 与 Java 侧 stdoutLimitBytes 说的必须是同一件事。
3. 状态码分档：调用方自己能修的一律 400 + 带内 detail，真服务端故障才 500——
   Task 12 的网关照这两档分开抛（400 → 这条指令的问题，喂回模型；500/连不上 → 沙箱的问题，
   交生命周期），所以一个普通的 cat 未命中不许占 500，而"镜像里没有 /bin/bash"这种
   Popen 级 ENOENT 也不许占 400。
4. 不许把客户端拖成超时：锁拿不到就 400 + code:"busy"（可重试的机器可读位），超时要杀干净整个进程组。
"""
import errno
import json
import os
import platform
import shutil
import signal
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

WORKSPACE = "/workspace"
PORT = 8000
STDOUT_LIMIT = 64 * 1024          # 字节；与 palink.sandbox.stdout-limit-bytes 同值，两侧都要限
ENTRY_LIMIT = 2000
DEFAULT_TIMEOUT = 60              # timeout_seconds 缺省/空/<=0 都走它
MAX_TIMEOUT = 600                 # 上限：更大的数没有意义（Pod 早就被 Task 13 收了）
BUSY_WAIT_SECONDS = 5             # /exec 串行锁最多排多久；排不到就 400 sandbox busy
KILL_GRACE_SECONDS = 5            # SIGKILL 之后再给管道这么多时间收尾

# 路径/权限类的 OSError：调用方换个参数就能修，归 400。
CLIENT_OS_ERRORS = (FileNotFoundError, NotADirectoryError, IsADirectoryError, PermissionError)
# 其他要归 400 的 errno：命令太长装不进 execve（Linux 单个参数 128 KiB 上限）、
# 路径过长、符号链接绕圈——都是"这条指令本身不行"，不是 agent 坏了。
CLIENT_ERRNOS = frozenset({errno.E2BIG, errno.ENAMETOOLONG, errno.ELOOP})


class SandboxBusy(ValueError):
    """串行锁排不到：换一个时刻再发一次就有可能成。

    带一个机器可读的 ``code``，网关（Task 12）据此把"正忙"和"你这条指令写错了"分开——
    上一版只有 ``detail`` 字串可认，改一句措辞就把调用方瞎了。响应形状是** additive** 的：
    ``detail`` 照旧留着，老网关不受影响。
    """

    code = "busy"


_lock = threading.Lock()

# 启动时看一眼就行：/healthz 不许每请求起子进程（那会让探针自己变成负载）。
NODE_PRESENT = shutil.which("node") is not None


def resolve(path):
    """把相对路径钉死在 WORKSPACE 内。

    越界（.. 或绝对路径指向外面）一律 ValueError：沙箱按 1 Agent 1 个复用，
    一个任务能读到别人的工作目录就等于没有隔离。
    """
    if not isinstance(path, str) or not path:
        raise ValueError("path 不能为空")
    candidate = path if os.path.isabs(path) else os.path.join(WORKSPACE, path)
    real = os.path.realpath(candidate)
    root = os.path.realpath(WORKSPACE)
    if real != root and not real.startswith(root + os.sep):
        raise ValueError("path 越出工作目录：" + path)
    return real


def clip(value):
    """按**字节**截断到 STDOUT_LIMIT，返回 (文本, 是否截断)。

    上一版数码点（len(str)），而 STDOUT_LIMIT、Java 侧 stdoutLimitBytes、README
    写的都是字节：上一版截出来的"64 KiB"汉字 stdout 实测响应体 393,279 字节
    （65,536 个码点 = 196,608 字节的字段值，再被 JSON 转义成 \\uXXXX 六个字符一个汉字）。
    现在先编码、按字节切、切点若落在 UTF-8 续字节（0b10xxxxxx）上就往前退到
    本字符的起始字节，再解码回来——汉字不会被劈成半个 U+FFFD，三处说的同一件事。

    bytes 分支是超时路径：POSIX 上 Popen._communicate 在 timed out 时把已经攒到的
    原始字节塞进 TimeoutExpired.stdout/stderr（run() 里 kill 之后补的那次
    communicate() 是 Windows 分支，别记错了）。实测镜像里的 3.12.15：
    "printf partial; sleep 4" + timeout=1 → ex.stdout=b'partial'、ex.stderr=None。
    不解码就是 json.dumps(bytes) 抛 TypeError → 整个 /exec 报 500，
    "超时 = 124 + 部分输出 + 超时标记"这条语义直接丢掉，而 Task 12 的期望表要它。
    """
    if value is None:
        return "", False
    data = value if isinstance(value, bytes) else value.encode("utf-8")
    if len(data) <= STDOUT_LIMIT:
        return data.decode("utf-8", errors="replace"), False
    cut = STDOUT_LIMIT
    while cut > 0 and (data[cut] & 0xC0) == 0x80:      # 续字节：往前退到字符边界
        cut -= 1
    return data[:cut].decode("utf-8", errors="replace"), True


def clamp_timeout(raw):
    """timeout_seconds：缺省/空/<=0 → DEFAULT_TIMEOUT，超过 → MAX_TIMEOUT，不是数 → 400。

    上一版写的是 `int(payload.get("timeout_seconds") or 60)`，实测两个后果：
    显式传 0 被 `or` 吞成 60（"立刻超时"这个意图没了），传 -5 直接把命令秒杀；
    传 1e999（JSON 里就是 inf）则 int(inf) 抛 OverflowError → 500。
    """
    if raw is None or raw == "":
        return DEFAULT_TIMEOUT
    if isinstance(raw, bool) or not isinstance(raw, (int, float)):
        raise ValueError("timeout_seconds 必须是数字")
    try:
        value = int(raw)
    except (ValueError, OverflowError):
        raise ValueError("timeout_seconds 不是有限整数：" + repr(raw))
    if value <= 0:
        return DEFAULT_TIMEOUT
    return min(value, MAX_TIMEOUT)


def kill_group(proc):
    """超时要杀整个进程组，不只是直接子进程。

    bash 对单命令做了 exec 优化时，杀 bash 恰好等于杀那条命令（评审上一轮就是这么
    测出"sleep 死了"的假象）；命令自己 fork 出后台进程（`cmd &`、npm/pip 的包装）
    就留下一堆孙进程，抢的正是这把锁要保护的那一个环境。
    Popen 用 start_new_session=True 起了独立进程组，这里 killpg 一锅端。
    """
    try:
        os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
    except OSError:      # 进程组已经没了（ESRCH）之类：退回到只杀直接子进程
        try:
            proc.kill()
        except OSError:
            pass


def run_command(command, timeout):
    """跑一条命令，返回 (exit_code, stdout_bytes, stderr_bytes, timed_out)。

    管道一律二进制：文本解码交给 clip()，这样"截断按字节"和"解码失败用
    U+FFFD 顶替"两件事在一处说清楚，不受 locale 影响。
    """
    proc = subprocess.Popen(["/bin/bash", "-lc", command], cwd=WORKSPACE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            start_new_session=True)
    try:
        out, err = proc.communicate(timeout=timeout)
        return proc.returncode, out, err, False
    except subprocess.TimeoutExpired as ex:
        kill_group(proc)
        try:
            # 进程组没了 → 管道关 → 这次能拿到 SIGKILL 之前攒下的和最后一点输出
            out, err = proc.communicate(timeout=KILL_GRACE_SECONDS)
            return 124, out, err, True
        except subprocess.TimeoutExpired:
            # 还有没进组的漏网进程（自己 setsid 过）攥着管道不放手：
            # 退回第一次异常里已经攒到的部分输出，别把响应也一起卡死。
            out, err = (ex.stdout or b""), (ex.stderr or b"")
            for stream in (proc.stdout, proc.stderr):
                if stream is not None:
                    try:
                        stream.close()
                    except OSError:
                        pass
            try:
                proc.wait(timeout=KILL_GRACE_SECONDS)
            except subprocess.TimeoutExpired:
                pass
            return 124, out, err, True


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass      # 默认打到 stderr 且带客户端 IP，这里不需要

    def _json(self, status, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        if self.close_connection:      # 只设标志不发头的话，客户端会按 keep-alive 打算复用这条连接，
            self.send_header("Connection", "close")     # 然后撞上没有交代的 EOF——长度出事时要明说
        self.end_headers()
        self.wfile.write(body)

    def _safe_json(self, status, payload):
        """客户端可能已经走了：写响应失败就关掉连接，别让异常在 except 里二次爆炸。"""
        try:
            self._json(status, payload)
        except OSError:
            self.close_connection = True

    def do_GET(self):
        if self.path != "/healthz":
            self._safe_json(404, {"ok": False, "detail": "not found"})
            return
        # ok 只代表"agent 活着能答话"；版本字段是看得见的东西：
        # python 直接取解释器自己（platform，不起子进程），node 拿镜像里声明的版本、
        # 但只有 node 二进制真在 PATH 上才报——装了个跑不起来的包不再谎报 22.14.0。
        # 二进制能不能真跑，由 Dockerfile 那层在构建时 assert（README 有写）。
        self._safe_json(200, {"ok": True,
                              "python": platform.python_version(),
                              "node": os.environ.get("NODE_VERSION", "") if NODE_PRESENT else ""})

    def do_POST(self):
        payload = self._body()
        if payload is None:      # _body 已经把 400/411 发出去了，或连接已不可用
            return
        try:
            if self.path == "/exec":
                self._exec(payload)
            elif self.path == "/files/read":
                self._read(payload)
            elif self.path == "/files/write":
                self._write(payload)
            elif self.path == "/files/list":
                self._list(payload)
            else:
                self._safe_json(404, {"ok": False, "detail": "not found"})
        except (ValueError,) + CLIENT_OS_ERRORS as ex:
            self._client_error(ex)
        except OSError as ex:                       # E2BIG / ENAMETOOLONG / ELOOP → 400
            if ex.errno in CLIENT_ERRNOS:
                self._client_error(ex)
            else:
                self._server_error(ex)
        except Exception as ex:      # 真服务端故障：500 + 原因，但别让一个请求打挂整个 agent
            self._server_error(ex)

    def _body(self):
        """读请求体，返回 dict；已经自行回了码就返回 None。

        长度这件事必须在这儿一次性兜住（实测两个洞）：
        - `int(self.headers.get("Content-Length") or 0)` 在 try 外面，坏值（"abc"、负数、
          两个值拼在一起）直接抛穿 handler → 连接被掐、客户端收到零字节响应。
        - 只认 Content-Length 就等于把 `Transfer-Encoding: chunked` 当空 body：
          后面的分块留在 socket 上，下一个流水线请求被当成垃圾方法名解析（实测 desync）。
        两者都是"响应要有、连接要关"。
        """
        if self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            self._safe_json(411, {"ok": False,
                                  "detail": "不支持 Transfer-Encoding，请改用 Content-Length"})
            return None
        raw = self.headers.get("Content-Length")
        if raw is None:
            return {}                                   # 没有 body：交给各接口自己去拒
        try:
            length = int(" ".join(raw.split()))         # 多值/带空格都在这一步暴露
        except (ValueError, TypeError):
            self.close_connection = True
            self._safe_json(400, {"ok": False, "detail": "Content-Length 不是整数：" + repr(raw)})
            return None
        if length < 0:
            self.close_connection = True
            self._safe_json(400, {"ok": False, "detail": "Content-Length 为负：" + str(length)})
            return None
        try:
            data = self.rfile.read(length)
        except OSError:
            self.close_connection = True
            return None                                 # socket 坏了，回不了话
        if len(data) < length:
            self.close_connection = True
            return None                                 # 客户端提前断开，同上
        try:
            payload = json.loads(data or b"{}")
        except (ValueError, UnicodeDecodeError) as ex:
            self._safe_json(400, {"ok": False, "detail": "入参不是 JSON：" + str(ex)})
            return None
        if not isinstance(payload, dict):               # 传数组/字符串进来时 .get 会抛 AttributeError
            self._safe_json(400, {"ok": False, "detail": "入参必须是 JSON 对象"})
            return None
        return payload

    def _client_error(self, ex):
        """4xx：这条指令本身不行（路径越界、文件不存在、命令太长、沙箱正忙）。"""
        detail = str(ex) if isinstance(ex, ValueError) else type(ex).__name__ + ": " + str(ex)
        payload = {"ok": False, "detail": detail}
        code = getattr(ex, "code", None)
        if code:
            payload["code"] = code          # 追加一位，老调用方按 detail 读仍然成立
        self._safe_json(400, payload)

    def _server_error(self, ex):
        """5xx：真服务端故障。Task 12 只该在这一档上认定"沙箱不可用"。"""
        self._safe_json(500, {"ok": False, "detail": type(ex).__name__ + ": " + str(ex)})

    def _exec(self, payload):
        command = payload.get("command")
        if not isinstance(command, str) or not command.strip():
            raise ValueError("command 不能为空")
        timeout = clamp_timeout(payload.get("timeout_seconds"))
        # 一个沙盒一次只跑一件事：并行跑会让 pip 与 npm 抢同一个环境。
        # 排队必须有上限（实测无上限时：两个 60s 的 exec 排队，网关在 execTimeout+10s
        # 就超时了，agent 还在慢慢跑、事后回 200——客户端看到的是"沙箱死了"）。
        if not _lock.acquire(True, BUSY_WAIT_SECONDS):
            raise SandboxBusy("sandbox busy")
        try:
            code, out, err, timed_out = run_command(command, timeout)
        except FileNotFoundError as ex:
            # Popen 起不来 = /bin/bash（或 /workspace 这个 cwd）不在镜像里。文件路由上的
            # FileNotFoundError 是"文件不存在"、归 400，而这里是"这个沙箱缺二进制"，
            # README 承诺的"缺二进制 → 500"说的就是这一条——上一版 CLIENT_OS_ERRORS 一刀切，
            # 服务端故障从 400 冒出来，网关按分档规则会把它当"这条指令写错了"，Pod 就再也不重建了。
            self._server_error(ex)
            return
        finally:
            _lock.release()
        out_text, out_trunc = clip(out)
        err_text, err_trunc = clip(err)
        if timed_out:      # 超时标记在截断之后追加，所以 stderr 可能比 64 KiB 多这几十字节
            err_text += "\n[超时 " + str(timeout) + "s 被终止]"
        self._safe_json(200, {"exit_code": 124 if timed_out else code,
                              "stdout": out_text, "stderr": err_text,
                              "truncated": out_trunc or err_trunc})

    def _read(self, payload):
        target = resolve(payload.get("path"))
        # newline=""：不许把 \r\n 折成 \n、也不许把落单的 \r 当换行。上一版用默认的
        # universal newlines，实测 40,960 随机字节读回来 size=38777、CRLF 文件每行
        # 少一个字符——size 根本不是文件的字节数，写回去就是数据损坏。
        with open(target, "r", encoding="utf-8", errors="replace", newline="") as handle:
            content = handle.read(STDOUT_LIMIT + 1)
        clipped, truncated = clip(content)
        # size 报的是"这次实际产出了多少字节"（UTF-8），不是文件字节数：
        # 文本文件两者相等；二进制里有非法序列被 U+FFFD 顶替时，以产出的为准。
        self._safe_json(200, {"ok": True, "content": clipped,
                              "size": len(clipped.encode("utf-8")), "truncated": truncated})

    def _write(self, payload):
        target = resolve(payload.get("path"))
        content = payload.get("content")
        if not isinstance(content, str):
            raise ValueError("content 必须是字符串")
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8", newline="") as handle:
            handle.write(content)
        self._safe_json(200, {"ok": True, "size": len(content.encode("utf-8"))})

    def _list(self, payload):
        target = resolve(payload.get("path") or ".")
        names = sorted(os.listdir(target))
        entries = []
        for name in names[:ENTRY_LIMIT]:
            full = os.path.join(target, name)
            try:
                # 每条各自兜住：/exec 可能正好删掉某个名字，getsize 会抛 FileNotFoundError，
                # 一个竞态不该把整份列表变成 500。
                is_dir = os.path.isdir(full)
                size = 0 if is_dir else os.path.getsize(full)
            except OSError:
                continue
            entries.append({"name": name, "dir": is_dir, "size": size})
        self._safe_json(200, {"ok": True, "entries": entries,
                              "truncated": len(names) > ENTRY_LIMIT})


if __name__ == "__main__":
    os.makedirs(WORKSPACE, exist_ok=True)
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
