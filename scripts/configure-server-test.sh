#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARGET_FILE="$ROOT_DIR/.env.server-test"

if [[ -e "$TARGET_FILE" ]]; then
  echo "配置文件已存在，拒绝覆盖：$TARGET_FILE" >&2
  echo "如需变更，请先备份并移走旧文件；加密密钥必须保留，否则已有凭据将无法解密。" >&2
  exit 1
fi

if ! command -v openssl >/dev/null 2>&1; then
  echo "缺少 openssl，无法安全生成应用密钥。" >&2
  exit 1
fi

ask() {
  local label="$1" default_value="${2:-}" value
  if [[ -n "$default_value" ]]; then
    read -r -p "$label [$default_value]: " value
    printf '%s' "${value:-$default_value}"
  else
    read -r -p "$label: " value
    [[ -n "$value" ]] || { echo "必填项不能为空：$label" >&2; exit 1; }
    printf '%s' "$value"
  fi
}

ask_optional() {
  local label="$1" value
  read -r -p "${label}（可留空）: " value
  printf '%s' "$value"
}

ask_secret() {
  local label="$1" value
  read -r -s -p "$label: " value
  printf '\n' >&2
  [[ -n "$value" ]] || { echo "必填秘密不能为空：$label" >&2; exit 1; }
  printf '%s' "$value"
}

ask_choice() {
  local label="$1" default_value="$2" allowed="$3" value
  read -r -p "$label [$default_value]: " value
  value="${value:-$default_value}"
  [[ " $allowed " == *" $value "* ]] || { echo "无效选项：$value；允许：$allowed" >&2; exit 1; }
  printf '%s' "$value"
}

validate_value() {
  local name="$1" value="$2"
  if [[ "$value" == *$'\n'* || "$value" == *$'\r'* ]]; then
    echo "$name 不能包含换行符。" >&2
    exit 1
  fi
}

write_env() {
  local name="$1" value="$2"
  validate_value "$name" "$value"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  printf '%s="%s"\n' "$name" "$value" >> "$TEMP_FILE"
}

echo "配置 AI Studio 服务器测试环境。输入内容只写入本机私密文件。"
web_origin="$(ask '浏览器实际访问 Origin，例如 https://studio-test.example.com')"
app_port="$(ask 'API 监听端口' '3100')"

mysql_host="$(ask 'MySQL 主机')"
mysql_port="$(ask 'MySQL 端口')"
mysql_user="$(ask 'MySQL 用户名')"
mysql_password="$(ask_secret 'MySQL 密码（隐藏输入）')"
mysql_database="$(ask '服务器测试数据库名')"
mysql_tls="$(ask_choice 'MySQL TLS 模式 required/disabled' 'required' 'required disabled')"
mysql_ca="$(ask_optional 'MySQL CA 文件绝对路径')"
mysql_servername="$(ask_optional 'MySQL TLS Server Name')"

redis_host="$(ask 'Redis 主机')"
redis_port="$(ask 'Redis 端口')"
redis_username="$(ask_optional 'Redis 用户名')"
redis_password="$(ask_secret 'Redis 密码（隐藏输入）')"
redis_db="$(ask '服务器测试 Redis DB 编号')"
redis_prefix="$(ask 'Redis 队列前缀' 'ai-studio:test:server')"
redis_tls="$(ask_choice 'Redis TLS 模式 required/disabled' 'required' 'required disabled')"
redis_ca="$(ask_optional 'Redis CA 文件绝对路径')"
redis_servername="$(ask_optional 'Redis TLS Server Name')"

minio_endpoint="$(ask 'MinIO S3 API Endpoint，包含 http:// 或 https://')"
minio_access_key="$(ask_secret 'MinIO Access Key（隐藏输入）')"
minio_secret_key="$(ask_secret 'MinIO Secret Key（隐藏输入）')"
minio_region="$(ask 'MinIO Region' 'us-east-1')"
minio_allow_http="false"
if [[ "$minio_endpoint" == http://* ]]; then minio_allow_http="true"; fi
minio_test_write="$(ask_choice '是否已授权写入 MinIO test/accounts 前缀 true/false' 'false' 'true false')"

allow_plaintext="false"
if [[ "$mysql_tls" == "disabled" || "$redis_tls" == "disabled" ]]; then
  allow_plaintext="$(ask_choice '远程非 TLS 连接是否已获得明确授权 true/false' 'false' 'true false')"
  [[ "$allow_plaintext" == "true" ]] || { echo "存在非 TLS 连接但未确认授权，拒绝生成配置。" >&2; exit 1; }
fi

admin_phone="$(ask_optional '初始测试管理员手机号；已有管理员时留空')"
admin_password=""
if [[ -n "$admin_phone" ]]; then admin_password="$(ask_secret '初始测试管理员密码（隐藏输入）')"; fi

TEMP_FILE="$(mktemp "$ROOT_DIR/.env.server-test.tmp.XXXXXX")"
trap 'rm -f "$TEMP_FILE"' EXIT
chmod 600 "$TEMP_FILE"

write_env APP_ENV test
write_env APP_HOST 0.0.0.0
write_env APP_PORT "$app_port"
write_env WEB_ORIGIN "$web_origin"
write_env MYSQL_HOST "$mysql_host"
write_env MYSQL_PORT "$mysql_port"
write_env MYSQL_USER "$mysql_user"
write_env MYSQL_PASSWORD "$mysql_password"
write_env MYSQL_DATABASE "$mysql_database"
write_env MYSQL_CONNECTION_LIMIT 4
write_env MYSQL_API_CONNECTION_LIMIT 12
write_env MYSQL_WORKER_CONNECTION_LIMIT 4
write_env MYSQL_TLS_MODE "$mysql_tls"
write_env MYSQL_TLS_CA_FILE "$mysql_ca"
write_env MYSQL_TLS_SERVERNAME "$mysql_servername"
write_env TEST_DATABASE_CONFIRMED "$mysql_database"
write_env AI_STUDIO_TEST_REMOTE_CONFIRM "$mysql_database"
write_env REDIS_HOST "$redis_host"
write_env REDIS_PORT "$redis_port"
write_env REDIS_USERNAME "$redis_username"
write_env REDIS_PASSWORD "$redis_password"
write_env REDIS_DB "$redis_db"
write_env REDIS_KEY_PREFIX "$redis_prefix"
write_env REDIS_TLS_MODE "$redis_tls"
write_env REDIS_TLS_CA_FILE "$redis_ca"
write_env REDIS_TLS_SERVERNAME "$redis_servername"
write_env CREDENTIAL_ENCRYPTION_KEY "$(openssl rand -hex 32)"
write_env SESSION_TOKEN_PEPPER "$(openssl rand -hex 32)"
write_env CAPTCHA_HMAC_KEY "$(openssl rand -hex 32)"
write_env ADMIN_PHONE "$admin_phone"
write_env ADMIN_INITIAL_PASSWORD "$admin_password"
write_env ASSET_DIRECTORY ./data/server-test-assets
write_env ASSET_MAX_BYTES 268435456
write_env ASSET_ACCOUNT_MAX_BYTES 10737418240
write_env MINIO_ENDPOINT "$minio_endpoint"
write_env MINIO_BUCKET studio
write_env MINIO_REGION "$minio_region"
write_env MINIO_ACCESS_KEY "$minio_access_key"
write_env MINIO_SECRET_KEY "$minio_secret_key"
write_env MINIO_ALLOW_HTTP "$minio_allow_http"
write_env MINIO_TEST_WRITE_ENABLED "$minio_test_write"
write_env MOCK_PROVIDER_ENABLED false
write_env TEST_CAPTCHA_ENABLED false
write_env LIVE_TEST_ENABLED false
write_env ALLOW_REMOTE_PLAINTEXT "$allow_plaintext"
write_env LIVE_TEST_ALLOWED_PROVIDERS ''
write_env LIVE_TEST_MAX_REQUESTS 0
write_env LIVE_TEST_BUDGET_AMOUNT 0
write_env LIVE_TEST_BUDGET_CURRENCY CNY
write_env VITE_ENABLE_VECTOR false

mv "$TEMP_FILE" "$TARGET_FILE"
trap - EXIT
chmod 600 "$TARGET_FILE"
echo "服务器测试配置已写入 ${TARGET_FILE}，权限 0600；秘密未回显。"
echo "下一步执行：pnpm server:test:check"
