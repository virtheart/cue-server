# 沙箱 DEV 镜像：Python 3.12 + Node 22 + 常用编译链，无桌面、无浏览器。
#
# python:3.12-slim 是官方多架构镜像（实测 index 含 linux/amd64 与 linux/arm64），
# Task 10 的准入校验就是冲着这两条 arm64/amd64 去的。若部署到出网受限的环境，
# 只改这一行为 dockerproxy.net/library/python:3.12-slim，其余不动。
FROM python:3.12-slim

# TARGETARCH 由 buildx 按目标架构注入（amd64 / arm64），Node 的官方压缩包用的是 x64 / arm64
ARG TARGETARCH
ARG NODE_VERSION=22.14.0

RUN apt-get update && apt-get install -y --no-install-recommends \
        bash ca-certificates curl xz-utils \
        build-essential git \
        pipx \
    && rm -rf /var/lib/apt/lists/*

# Node 22 走 nodejs.org 官方发布（实测可达），解压到 /usr/local 后按架构取名
RUN set -eux; \
    node_arch="x64"; \
    if [ "$TARGETARCH" = "arm64" ]; then node_arch="arm64"; fi; \
    curl -fsSL "https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-${node_arch}.tar.xz" \
        -o /tmp/node.tar.xz; \
    tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1; \
    rm /tmp/node.tar.xz; \
    node -v; npm -v

# 这两个环境变量给 /healthz 报版本用，也方便定位"哪一侧的运行时没装上"
ENV PYTHON_VERSION=3.12 \
    NODE_VERSION=${NODE_VERSION} \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    npm_config_update_notifier=false \
    HOME=/workspace

WORKDIR /workspace
COPY agent.py /usr/local/bin/sandbox-agent.py

EXPOSE 8000

# 以 uid 1000 运行：pip install --user 与 npm 缓存都需要一个可写的 HOME，
# 而 root 身份在容器里没必要（Pod 本身已经是隔离边界，隔离单位是 Agent）。
RUN useradd -u 1000 -m sbx && chown -R 1000:1000 /workspace
USER 1000:1000

CMD ["python3", "/usr/local/bin/sandbox-agent.py"]
