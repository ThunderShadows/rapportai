FROM python:3.12-slim-bookworm
COPY --from=ghcr.io/astral-sh/uv:0.11.33 /uv /uvx /bin/
WORKDIR /app
COPY backend/agent-service/pyproject.toml backend/agent-service/uv.lock ./
COPY backend/agent-service/src ./src
COPY frontend/console /console
RUN uv sync --frozen --no-dev \
    && useradd --system --uid 10001 --create-home app \
    && chown -R app /app /console
ENV PATH="/app/.venv/bin:$PATH" \
    CONSOLE_STATIC_DIR=/console
USER app
EXPOSE 8000
CMD ["uvicorn", "agent_service.main:app", "--host", "0.0.0.0", "--port", "8000"]
