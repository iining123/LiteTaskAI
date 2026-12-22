FROM python:3.12-slim
WORKDIR /app
COPY pyproject.toml ./
COPY src ./src
RUN pip install --no-cache-dir .
COPY config ./config
COPY migrations ./migrations
COPY alembic.ini ./
RUN mkdir -p /app/state && useradd --system --uid 10001 billing && chown -R billing:billing /app
USER billing
EXPOSE 8085
CMD ["sh", "-c", "alembic upgrade head && exec uvicorn billing_service.main:app --host 0.0.0.0 --port 8085"]
