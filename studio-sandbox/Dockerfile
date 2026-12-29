FROM ghcr.io/astral-sh/uv:0.12.10 AS uv
FROM docker:27.5.1-cli AS docker-cli
FROM python:3.12.14-slim-bookworm
WORKDIR /opt/studio
COPY --from=uv /uv /usr/local/bin/uv
COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/docker
COPY pyproject.toml uv.lock ./
RUN UV_PYTHON_DOWNLOADS=never uv sync --frozen --no-dev --no-install-project
COPY studio_sandbox ./studio_sandbox
ENV PATH=/opt/studio/.venv/bin:$PATH PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 UVICORN_HOST=0.0.0.0 UVICORN_PORT=8092
ENV STUDIO_ENV=production STUDIO_SESSION_SANDBOX_LOCAL_DOCKER=false STUDIO_SKILL_SANDBOX_ENABLED=false
USER 10001:10001
EXPOSE 8092
ENTRYPOINT ["uvicorn","studio_sandbox.app:app","--workers","1","--no-access-log","--no-proxy-headers","--no-server-header","--lifespan","on"]
