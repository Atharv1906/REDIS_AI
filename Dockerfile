FROM python:3.13-slim
WORKDIR /app
RUN addgroup --system --gid 10001 cache \
    && adduser --system --uid 10001 --gid 10001 --home /app cache
COPY src/cache_server /app/cache_server
COPY server.py /app/server.py
USER 10001
EXPOSE 6379
CMD ["python", "server.py", "--host", "0.0.0.0"]
