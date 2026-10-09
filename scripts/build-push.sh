#!/usr/bin/env bash
#
# palink-server：Maven 打包 -> 构建镜像 -> 推送华为云 SWR
#
# 用法:
#   export SWR_USER='cn-north-4@HPUAZUBD9WKABNPZNUSD'
#   export SWR_PASSWORD='xxxx'
#   export SWR_NAMESPACE='virtheart'                        # 可选，默认 virtheart
#   export SWR_REGISTRY='swr.cn-north-4.myhuaweicloud.com'  # 可选
#   ./scripts/build-push.sh
#
# 版本号取仓库根的 VERSION 文件（如 0.0.1 -> tag v0.0.1），推送成功后补丁号 +1。
# 手动把 VERSION 改成 0.1.0 或 1.0.0 也照样只加最后一位（-> 0.1.1 / 1.0.1）。
#
set -euo pipefail

REGISTRY="${SWR_REGISTRY:-swr.cn-north-4.myhuaweicloud.com}"
NAMESPACE="${SWR_NAMESPACE:-virtheart}"
IMAGE_NAME="${IMAGE_NAME:-palink-server}"

# 凭据必须通过环境变量传入，禁止硬编码
if [[ -z "${SWR_USER:-}" || -z "${SWR_PASSWORD:-}" ]]; then
  echo "错误: 请先设置环境变量 SWR_USER 和 SWR_PASSWORD" >&2
  exit 1
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

VERSION_FILE="$REPO_ROOT/VERSION"
VERSION="$(tr -d '[:space:]' < "$VERSION_FILE")"
IMAGE="${REGISTRY}/${NAMESPACE}/${IMAGE_NAME}:v${VERSION}"

# 1. Maven 打包（单模块）
echo "==> [1/5] Maven 打包: mvn clean package -DskipTests"
mvn clean package -DskipTests

# 2. 构建镜像（华为云为 x86_64 服务器，必须显式指定 amd64，默认会用 Mac 的 arm64；
#    --provenance=false --sbom=false 关闭 attestation，否则 SWR 解析不了 OCI index 会拒绝推送）
echo "==> [2/5] 构建镜像: ${IMAGE}"
docker build --platform linux/amd64 --provenance=false --sbom=false -f Dockerfile -t "$IMAGE" .

# 3. 登录华为云 SWR
echo "==> [3/5] docker login ${REGISTRY}"
echo "$SWR_PASSWORD" | docker login -u "$SWR_USER" --password-stdin "$REGISTRY"

# 4. 推送镜像
echo "==> [4/5] 推送镜像: ${IMAGE}"
docker push "$IMAGE"

# 5. 推送成功才推进版本号，中途失败下次仍用同一个号
IFS=. read -r MAJOR MINOR PATCH <<< "$VERSION"
NEXT="${MAJOR}.${MINOR}.$((PATCH + 1))"
printf '%s\n' "$NEXT" > "$VERSION_FILE"

echo "==> [5/5] 完成: ${IMAGE}（VERSION 已推进到 ${NEXT}，下次是 v${NEXT}）"