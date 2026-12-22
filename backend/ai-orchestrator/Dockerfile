FROM python:3.12-slim

WORKDIR /app
COPY pyproject.toml ./
COPY src ./src
RUN pip install --no-cache-dir .

# 配置目录在部署时以 volume 覆盖挂载；镜像内的副本只作默认值
COPY config ./config
COPY migrations ./migrations
COPY alembic.ini ./
COPY scripts/entrypoint.sh ./scripts/entrypoint.sh
RUN chmod +x ./scripts/entrypoint.sh

ENV CONFIG_DIR=/app/config
EXPOSE 8000
ENTRYPOINT ["/app/scripts/entrypoint.sh"]
CMD ["uvicorn", "ai_orchestrator.main:app", "--host", "0.0.0.0", "--port", "8000"]
