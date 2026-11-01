#!/usr/bin/env bash

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LOCAL_REPO="${AI_STUDIO_LOCAL_REPO:-$SCRIPT_DIR/studio}"
GITHUB_REPO="${AI_STUDIO_GITHUB_REPO:-Jia0201/AI-Studio}"
GIT_FETCH_URL="${AI_STUDIO_GIT_FETCH_URL:-https://ghfast.top/https://github.com/$GITHUB_REPO.git}"
SERVER="${AI_STUDIO_SERVER:-root@118.25.110.10}"
SSH_KEY="${AI_STUDIO_SSH_KEY:-/Users/ahs/project/服务器管理/default_4_4G.pem}"
REMOTE_REPO="${AI_STUDIO_REMOTE_REPO:-/home/project/ai-studio}"
PUBLIC_URL="${AI_STUDIO_PUBLIC_URL:-http://118.25.110.10:38790/home/ai-studio}"
NPM_REGISTRY="${AI_STUDIO_NPM_REGISTRY:-https://registry.npmmirror.com}"

usage() {
  cat <<'EOF'
用法：./deploy-ai-studio.sh

自动执行：
  1. 获取 GitHub main 最新提交并校验本地工作区
  2. 通过 SSH 密钥同步完整 Git 提交到测试服务器
  3. 安装依赖、修复 CentOS 运行时原生模块路径
  4. 执行环境检查、迁移、公共目录发布与安全升级
  5. 构建并重启 API、Worker，最后检查公网健康状态

可通过 AI_STUDIO_LOCAL_REPO、AI_STUDIO_SERVER、AI_STUDIO_SSH_KEY、
AI_STUDIO_REMOTE_REPO、AI_STUDIO_PUBLIC_URL 等环境变量覆盖默认值。
EOF
}

if [[ "${1:-}" == "--help" || "${1:-}" == "-h" ]]; then
  usage
  exit 0
fi
if [[ $# -ne 0 ]]; then
  usage >&2
  exit 2
fi

for command_name in git gh ssh scp curl; do
  command -v "$command_name" >/dev/null || {
    echo "缺少本地命令：$command_name" >&2
    exit 1
  }
done

[[ -d "$LOCAL_REPO/.git" ]] || {
  echo "本地仓库不存在：$LOCAL_REPO" >&2
  exit 1
}
[[ -r "$SSH_KEY" ]] || {
  echo "SSH 密钥不可读：$SSH_KEY" >&2
  exit 1
}

ssh_options=(
  -o BatchMode=yes
  -o StrictHostKeyChecking=yes
  -i "$SSH_KEY"
)

cd "$LOCAL_REPO"
[[ "$(git branch --show-current)" == "main" ]] || {
  echo "本地仓库必须位于 main 分支。" >&2
  exit 1
}
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
  echo "本地存在未提交的受跟踪文件，已停止部署：" >&2
  git status --short >&2
  exit 1
fi

echo "[1/7] 获取 GitHub 最新 main..."
latest_sha="$(gh api "repos/$GITHUB_REPO/commits/main" --jq .sha)"
GIT_TERMINAL_PROMPT=0 git \
  -c http.version=HTTP/1.1 \
  -c credential.helper= \
  -c 'credential.helper=!f() { echo username=x-access-token; echo "password=$(gh auth token)"; }; f' \
  fetch --no-tags "$GIT_FETCH_URL" main
git merge --ff-only FETCH_HEAD
local_sha="$(git rev-parse HEAD)"
[[ "$local_sha" == "$latest_sha" ]] || {
  echo "提交校验失败：GitHub=$latest_sha，本地=$local_sha" >&2
  exit 1
}

bundle_path="$(mktemp /tmp/ai-studio-deploy.XXXXXX.bundle)"
unlink "$bundle_path"
cleanup() {
  [[ ! -e "$bundle_path" ]] || unlink "$bundle_path"
}
trap cleanup EXIT

echo "[2/7] 打包并上传提交 $latest_sha..."
git bundle create "$bundle_path" main
git bundle verify "$bundle_path" >/dev/null
remote_bundle="/tmp/$(basename "$bundle_path")"
scp "${ssh_options[@]}" "$bundle_path" "$SERVER:$remote_bundle"

echo "[3/7] 更新服务器代码并安装依赖..."
ssh "${ssh_options[@]}" "$SERVER" bash -s -- "$REMOTE_REPO" "$remote_bundle" "$latest_sha" "$NPM_REGISTRY" <<'REMOTE'
set -Eeuo pipefail

remote_repo="$1"
bundle_path="$2"
expected_sha="$3"
npm_registry="$4"

case "$bundle_path" in
  /tmp/ai-studio-deploy.*.bundle) ;;
  *) echo "拒绝清理非部署临时文件：$bundle_path" >&2; exit 1 ;;
esac
cleanup_remote() {
  [[ ! -e "$bundle_path" ]] || unlink "$bundle_path"
}
trap cleanup_remote EXIT

export PATH=/opt/ai-studio/runtime/patched/bin:/opt/ai-studio/runtime/current/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
unset LD_LIBRARY_PATH

cd "$remote_repo"
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
  echo "服务器存在未提交的受跟踪文件，已停止部署：" >&2
  git status --short >&2
  exit 1
fi

git fetch "$bundle_path" main:refs/remotes/bundle/latest
git merge --ff-only refs/remotes/bundle/latest
[[ "$(git rev-parse HEAD)" == "$expected_sha" ]] || {
  echo "服务器提交校验失败。" >&2
  exit 1
}

pnpm install --frozen-lockfile --registry="$npm_registry"

# CentOS 7 使用隔离的 Node 22 / Rocky 8 运行时；pnpm install 后恢复原生模块 RPATH。
runtime_rpath=/opt/ai-studio/runtime/rocky8/usr/lib64:/opt/ai-studio/runtime/rocky8/lib64
find node_modules/.pnpm -name '*.node' -type f -exec patchelf --set-rpath "$runtime_rpath" {} \;
sharp_module="$(find node_modules/.pnpm -path '*@img/sharp-linux-x64/lib/*.node' -type f | head -n 1)"
vips_file="$(find node_modules/.pnpm -path '*@img/sharp-libvips-linux-x64/lib/libvips-cpp.so*' -type f | head -n 1)"
if [[ -n "$sharp_module" && -n "$vips_file" ]]; then
  vips_dir="$(dirname "$(readlink -f "$vips_file")")"
  patchelf --set-rpath "$vips_dir:$runtime_rpath" "$sharp_module"
fi

echo "[4/7] 检查环境、迁移数据库并发布公共目录..."
pnpm server:test:check
pnpm server:test:migrate
pnpm server:test:catalog

echo "[5/7] 预览并应用公共模型升级..."
preview_output="$(pnpm --silent server:test:catalog:upgrade:preview)"
printf '%s\n' "$preview_output"
PREVIEW_OUTPUT="$preview_output" node --input-type=module - <<'NODE'
const text=process.env.PREVIEW_OUTPUT??'';
const start=text.indexOf('{');
if(start<0)throw new Error('无法解析公共模型升级预览');
const preview=JSON.parse(text.slice(start));
const destructive=(preview.items??[]).filter(item=>(item.droppedParameters??[]).length>0);
if(destructive.length){
  console.error('升级预览包含 droppedParameters，已停止自动部署：');
  console.error(JSON.stringify(destructive,null,2));
  process.exit(42);
}
NODE
pnpm server:test:catalog:upgrade:apply

echo "[6/7] 构建并重启 API、Worker..."
pnpm build
systemctl restart ai-studio-api.service ai-studio-worker.service
systemctl is-active --quiet ai-studio-api.service
systemctl is-active --quiet ai-studio-worker.service

echo "[7/7] 检查服务器健康状态..."
ready=false
for _ in {1..20}; do
  if curl --fail --silent --show-error --max-time 5 http://127.0.0.1:3100/api/ready >/dev/null; then
    ready=true
    break
  fi
  sleep 1
done
[[ "$ready" == true ]] || {
  journalctl -u ai-studio-api.service -u ai-studio-worker.service --since '5 minutes ago' --no-pager -n 100 >&2
  exit 1
}

echo "SERVER_COMMIT=$(git rev-parse HEAD)"
echo "API=$(systemctl is-active ai-studio-api.service)"
echo "WORKER=$(systemctl is-active ai-studio-worker.service)"
REMOTE

echo "检查公网地址：$PUBLIC_URL"
if [[ "$PUBLIC_URL" =~ ^(https?://[^/]+) ]]; then
  public_origin="${BASH_REMATCH[1]}"
else
  echo "公网地址格式无效：$PUBLIC_URL" >&2
  exit 1
fi
curl --fail --silent --show-error --max-time 15 "$public_origin/api/ready" >/dev/null
web_status="$(curl --silent --show-error --max-time 15 -o /dev/null -w '%{http_code}' "$PUBLIC_URL")"
[[ "$web_status" == "200" ]] || {
  echo "公网页面检查失败：HTTP $web_status" >&2
  exit 1
}

echo "部署完成：$latest_sha"
echo "访问地址：$PUBLIC_URL"
