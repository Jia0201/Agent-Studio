# syntax=docker/dockerfile:1
# 服务器交付：正式 AgentScope 执行服务；持久准入与授权由既有 Node 控制面负责。
ARG PYTHON_IMAGE=python:3.12.14-slim-bookworm
ARG UV_IMAGE=ghcr.io/astral-sh/uv:0.12.10

FROM ${UV_IMAGE} AS uv

FROM ${PYTHON_IMAGE} AS builder
COPY --from=uv /uv /usr/local/bin/uv
ENV UV_PYTHON_DOWNLOADS=never \
    UV_LINK_MODE=copy \
    UV_COMPILE_BYTECODE=1
WORKDIR /app
COPY pyproject.toml uv.lock README.md ./
RUN uv sync --frozen --no-dev --no-install-project
COPY src ./src
RUN uv sync --frozen --no-dev --no-editable

FROM ${PYTHON_IMAGE} AS runtime
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PATH=/app/.venv/bin:$PATH \
    XDG_CACHE_HOME=/tmp/cache
WORKDIR /app
RUN groupadd --gid 10001 runtime && useradd --uid 10001 --gid 10001 --no-create-home runtime
COPY --from=builder --chown=10001:10001 /app/.venv /app/.venv
USER 10001:10001
EXPOSE 8091
# ready验证版本、服务身份、CP地址和构建身份；不替代真实运行验证。
HEALTHCHECK --interval=30s --timeout=3s --start-period=20s --retries=3 \
    CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8091/health/ready', timeout=2).close()"]
# 不允许未配置/过短共享身份启动，也不把令牌打印到日志。
ENTRYPOINT ["/bin/sh", "-c", "if [ ${#AGENT_RUNTIME_AUTH_KEY} -lt 32 ] || [ -z \"$AGENT_CONTROL_PLANE_URL\" ] || [ -z \"$AGENT_RUNTIME_IMAGE_DIGEST\" ]; then echo 'Runtime 身份、控制面地址或构建摘要未完整配置' >&2; exit 78; fi; exec \"$@\"", "runtime-entrypoint"]
# 单worker便于排空；持久幂等由平台数据库负责，不靠进程Map。
CMD ["uvicorn", "ai_studio_agent_runtime.app:app", "--host", "0.0.0.0", "--port", "8091", "--workers", "1", "--no-access-log"]
