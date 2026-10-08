# 沙箱 DEV 镜像：Python 3.12 + Node 22 + 常用编译链，无桌面、无浏览器。
#
# python:3.12-slim 是官方多架构镜像（实测 index 含 linux/amd64 与 linux/arm64），
# Task 10 的准入校验就是冲着这两条 arm64/amd64 去的。若部署到出网受限的环境，
# 只改这一行为 dockerproxy.net/library/python:3.12-slim，其余不动。
# 浮动 tag 会漂：本次实测用到的基础镜像按 digest 记在 README 的推送配方里
# （python@sha256:05cda9777409…），补丁号换了至少有个地方能对照。
FROM python:3.12-slim

# TARGETARCH 由 buildx 按目标架构注入（amd64 / arm64），Node 的官方压缩包用的是 x64 / arm64
ARG TARGETARCH
ARG NODE_VERSION=22.14.0

# bash 显式列出来只是给人看的（slim 里本来就有，这层是个 no-op）；
# pipx 上一版装了但镜像里没有任何地方用它——删掉，它连整棵 Python 依赖树一起拖进来。
RUN apt-get update && apt-get install -y --no-install-recommends \
        bash ca-certificates curl xz-utils \
        build-essential git \
    && rm -rf /var/lib/apt/lists/*

# Node 22 走 nodejs.org 官方发布（实测可达），解压到 /usr/local 后按架构取名。
# 三道校验，都是评审实测逼出来的：
# 1) 架构名不许猜——legacy builder 不注入 TARGETARCH，上一版会静默给 arm64 挑 x64 的包；
# 2) tarball 要与官方 SHASUMS256.txt（实测 200 可达）逐字节对上，镜像站被劫持也拦得住；
# 3) 装完的 node -v 必须真的是声明的那个版本，否则"装了但没装进 PATH"到 Pod 里才暴露。
RUN set -eux; \
    case "$TARGETARCH" in \
        amd64) node_arch="x64" ;; \
        arm64) node_arch="arm64" ;; \
        "") echo "TARGETARCH 为空：这个 builder 不注入它（legacy docker builder 就是这样）。" \
             "请改用 buildx，或显式 --build-arg TARGETARCH=amd64|arm64；" \
             "让它自己猜，arm64 会静默装成 x64 的包。" >&2; exit 1 ;; \
        *) echo "不支持的 TARGETARCH=$TARGETARCH：Node 官方只出 x64/arm64 两种 Linux 包" >&2; exit 1 ;; \
    esac; \
    dist="https://nodejs.org/dist/v${NODE_VERSION}"; \
    tarball="node-v${NODE_VERSION}-linux-${node_arch}.tar.xz"; \
    curl -fsSL "$dist/$tarball" -o /tmp/node.tar.xz; \
    curl -fsSL "$dist/SHASUMS256.txt" -o /tmp/SHASUMS256.txt; \
    expected=$(awk -v f="$tarball" '$2 == f { print $1 }' /tmp/SHASUMS256.txt); \
    test -n "$expected" || { echo "SHASUMS256.txt 里没有 $tarball 这一条" >&2; exit 1; }; \
    actual=$(sha256sum /tmp/node.tar.xz | cut -d' ' -f1); \
    test "$actual" = "$expected" || { echo "Node 包 sha256 不符：$actual != $expected" >&2; exit 1; }; \
    tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1; \
    rm /tmp/node.tar.xz /tmp/SHASUMS256.txt; \
    test "$(node -v)" = "v${NODE_VERSION}"; \
    node -v; npm -v

# /healthz 的 node 字段是"启动时看得见二进制才报声明值"，而"二进制真能跑"在这层 assert：
# 装不上、PATH 里没有、跑不起来——构建当场失败，不给它活着进 Pod 的机会。
# Python 那侧不再靠 ENV 声明：agent 直接问解释器自己（platform.python_version()）。
RUN set -eux; \
    node -v; npm -v; \
    python3 -V; pip -V; \
    python3 -c "import sys; assert sys.version_info[:2] == (3, 12), sys.version"; \
    node -e "console.log('sandbox node ok')"

ENV NODE_VERSION=${NODE_VERSION} \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    npm_config_update_notifier=false \
    HOME=/workspace

WORKDIR /workspace
COPY agent.py /usr/local/bin/sandbox-agent.py

EXPOSE 8000

# 以 uid 1000 运行：pip install --user 与 npm 缓存都需要一个可写的 HOME，
# 而 root 身份在容器里没必要（Pod 本身已经是隔离边界，隔离单位是 Agent）。
# 注意：uid 1000 在容器内的读写不是安全边界，边界是 Pod（见 README"暴露面"一节）。
RUN useradd -u 1000 -m sbx && chown -R 1000:1000 /workspace
USER 1000:1000

CMD ["python3", "/usr/local/bin/sandbox-agent.py"]
