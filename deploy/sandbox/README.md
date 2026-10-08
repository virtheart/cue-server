# 沙箱 DEV 镜像（`palink-sandbox-dev`）

一个 headless 的开发容器：Python 3.12 + Node 22 + 常用编译链，无桌面、无浏览器。
容器里跑 `agent.py`（标准库 `http.server`，监听 8000），Java 侧（Task 12）通过
Kubernetes API server 的 pod-proxy 打这四个 POST 与一个 `/healthz`。

## 接口（Task 12 按这个名字与形状编码，改动要同步）

| 路径 | 入参 | 返回 |
| --- | --- | --- |
| `GET /healthz` | — | `{"ok":true,"python":"3.12","node":"22.14.0"}` |
| `POST /exec` | `{"command","timeout_seconds"}` | `{"exit_code","stdout","stderr","truncated"}` |
| `POST /files/read` | `{"path"}` | `{"ok","content","size","truncated"}` |
| `POST /files/write` | `{"path","content"}` | `{"ok","size"}` |
| `POST /files/list` | `{"path"}` | `{"ok","entries":[{"name","dir","size"}]}` |

- 工作目录固定 `/workspace`，`path` 相对它；`..` 或绝对路径越出的一律 **400**（1 Agent = 1 个沙箱、
  跨任务复用，能读到 `/workspace` 外就等于没有隔离）。
- `timeout_seconds` 到点 → `exit_code:124`，带回已产生的部分输出，stderr 末尾追加超时标记。
- `stdout`/`stderr` 各自截断 64 KiB（`agent.py` 里的 `STDOUT_LIMIT`）。这个数字与 Java 侧
  `palink.sandbox.stdout-limit-bytes`（`SandboxProperties.stdoutLimitBytes`）**同值但各自持有**：
  容器侧常量随镜像走，Java 侧只是自己的预期值，不做配置下传，改任何一侧都要同步另一侧。
- `/exec` 内部串行（一把 `threading.Lock`）：并行跑会让 pip 与 npm 抢同一个环境。

## 可达性实测（2026-10-08，本机 arm64 + OrbStack）

- **Docker Hub 可达**：`registry-1.docker.io` 应答，`FROM python:3.12-slim` 直接构建成功；
  `docker manifest inspect -v python:3.12-slim` 的 index 里确实有 `linux/amd64` 与 `linux/arm64`
  两条（Task 10 的准入校验就是冲这两条去的）。
- **nodejs.org 可达**：`https://nodejs.org/dist/v22.14.0/…` 的 tar.xz 拉得下来，Node 走官方发布而不是镜像。
- **deb.debian.org 可达**：`apt-get install` 那层正常装（bash、ca-certificates、curl、xz-utils、
  build-essential、git、pipx）。
- 出网受限的环境只改一行：`FROM dockerproxy.net/library/python:3.12-slim`，其余不动（Node 与 apt
  那两层要不要换源是另一件事，本镜像不预置）。
- 推送目标 `swr.cn-north-4.myhuaweicloud.com`：`/v2/` 实测返回 **401** = 服务在线且要凭据。
  凭据由他给，**不进仓库**（也不写进 Dockerfile、README 或任何测试参数）。

## 本地单架构调试（不需要推送）

```bash
cd deploy/sandbox
docker buildx use orbstack
docker buildx build --platform linux/arm64 -t palink-sandbox-dev:local --load .
```

k3s 节点本身就是 arm64，`imagePullPolicy: IfNotPresent` 下这个本地 tag 直接就能起 Pod，
不推仓库也能跑 Task 12 之后的联调。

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
- 验一下导出结果（顶层应恰好 1 个 manifest，指向 nested index，且无 unknown 平台条目）：
  `tar -xOf /tmp/sbx-multi.tar index.json | python3 -c "import sys,json;d=json.load(sys.stdin);print(len(d['manifests']))"`
- `docker buildx imagetools inspect` 能直接看各架构条目，但要先推到仓库。

## 推送

```bash
docker buildx use palink-multi
docker buildx build --platform linux/amd64,linux/arm64 --provenance=false --sbom=false \
    -t swr.cn-north-4.myhuaweicloud.com/virtheart/palink-sandbox-dev:<日期> --push .
```

命名空间用既有的 `virtheart`，tag 用日期；推上去之后记得把 `palink.sandbox.image` 指到这个引用，
并让 Task 10 的准入校验实跑一次（Ruling 37：SWR 要凭据，匿名读会落 UNVERIFIED）。
