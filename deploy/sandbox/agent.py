#!/usr/bin/env python3
"""沙箱容器里的执行面：四个 POST 加一个 /healthz。

只做四件事——执行命令、读文件、写文件、列目录——语义上必须做的那几件
（限时、截断 stdout、拿退出码、路径不许越出 /workspace）在这里做，
Java 侧不再重复实现一遍。

不用第三方框架是刻意的：镜像里装 FastAPI/uvicorn 会让"pip 能不能用"这件事
变成沙箱起不起来的前置条件，而标准库 http.server 足够，且镜像不用多一层依赖。
"""
import json
import os
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

WORKSPACE = "/workspace"
PORT = 8000
STDOUT_LIMIT = 64 * 1024          # 与 palink.sandbox.stdout-limit-bytes 同值，两侧都要限
ENTRY_LIMIT = 2000

_lock = threading.Lock()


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


def clip(text):
    if text is None:
        return "", False
    if isinstance(text, bytes):
        # 超时时一定会走到这里，而且必须解码：CPython 的 run() 在 kill 之后为了拿回
        # 已产生的部分输出又 communicate() 了一次，那一次交回的是原始 bytes
        # （text=True 只作用于第一条 communicate 的返回值）。实测镜像里的 3.12.14：
        # "printf partial; sleep 4" + timeout=1 → ex.stdout=b'partial'、ex.stderr=None。
        # 不解码就是 json.dumps(bytes) 抛 TypeError → 整个 /exec 报 500，
        # "超时 = 124 + 部分输出 + 超时标记"这条语义直接丢掉，而 Task 12 的期望表要它。
        text = text.decode("utf-8", errors="replace")
    if len(text) <= STDOUT_LIMIT:
        return text, False
    return text[:STDOUT_LIMIT], True


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass      # 默认打到 stderr 且带客户端 IP，这里不需要

    def _json(self, status, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path != "/healthz":
            self._json(404, {"ok": False, "detail": "not found"})
            return
        self._json(200, {"ok": True, "python": os.environ.get("PYTHON_VERSION", ""),
                         "node": os.environ.get("NODE_VERSION", "")})

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        try:
            payload = json.loads(self.rfile.read(length) or b"{}")
        except (ValueError, UnicodeDecodeError) as ex:
            self._json(400, {"ok": False, "detail": "入参不是 JSON：" + str(ex)})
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
                self._json(404, {"ok": False, "detail": "not found"})
        except ValueError as ex:
            self._json(400, {"ok": False, "detail": str(ex)})
        except Exception as ex:      # 一律转成 500 + 原因，别让一个请求打挂整个 agent
            self._json(500, {"ok": False, "detail": type(ex).__name__ + ": " + str(ex)})

    def _exec(self, payload):
        command = payload.get("command")
        if not isinstance(command, str) or not command.strip():
            raise ValueError("command 不能为空")
        timeout = int(payload.get("timeout_seconds") or 60)
        with _lock:      # 一个沙盒一次只跑一件事：并行跑会让 pip 与 npm 抢同一个环境
            try:
                done = subprocess.run(["/bin/bash", "-lc", command], cwd=WORKSPACE,
                                      capture_output=True, text=True, timeout=timeout)
            except subprocess.TimeoutExpired as ex:
                out, err = (ex.stdout or ""), (ex.stderr or "")
                self._json(200, {"exit_code": 124, "stdout": clip(out)[0], "stderr":
                                 clip(err)[0] + "\n[超时 " + str(timeout) + "s 被终止]",
                                 "truncated": clip(out)[1] or clip(err)[1]})
                return
        self._json(200, {"exit_code": done.returncode, "stdout": clip(done.stdout)[0],
                         "stderr": clip(done.stderr)[0],
                         "truncated": clip(done.stdout)[1] or clip(done.stderr)[1]})

    def _read(self, payload):
        target = resolve(payload.get("path"))
        with open(target, "r", encoding="utf-8", errors="replace") as handle:
            content = handle.read(STDOUT_LIMIT + 1)
        clipped, truncated = clip(content)
        self._json(200, {"ok": True, "content": clipped, "size": len(clipped), "truncated": truncated})

    def _write(self, payload):
        target = resolve(payload.get("path"))
        content = payload.get("content")
        if not isinstance(content, str):
            raise ValueError("content 必须是字符串")
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8") as handle:
            handle.write(content)
        self._json(200, {"ok": True, "size": len(content)})

    def _list(self, payload):
        target = resolve(payload.get("path") or ".")
        entries = []
        for name in sorted(os.listdir(target))[:ENTRY_LIMIT]:
            full = os.path.join(target, name)
            entries.append({"name": name, "dir": os.path.isdir(full),
                            "size": os.path.getsize(full) if os.path.isfile(full) else 0})
        self._json(200, {"ok": True, "entries": entries})


if __name__ == "__main__":
    os.makedirs(WORKSPACE, exist_ok=True)
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
