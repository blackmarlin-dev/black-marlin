# The app's image. It packages the distribution `marlin build` writes to build/install/shelf:
#
#   marlin build && docker build -t shelf .
#
# Building inside Docker needs Black Marlin from Maven Central, which 0.x isn't on yet.
FROM eclipse-temurin:25-jre

RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY build/install/shelf/ ./
# A training run starts the app once and writes Java's AOT cache, so containers start with its
# classes already loaded and linked. It needs no database or settings and always succeeds.
RUN MARLIN_PROFILE=prod JAVA_OPTS="-XX:AOTCacheOutput=/app/app.aot" /app/bin/shelf --marlin.aot.train=true
USER 10001

# Containers run the prod profile; its settings come from environment variables (see .env.example).
ENV MARLIN_PROFILE=prod \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -XX:AOTCache=/app/app.aot"
EXPOSE 6275
# The image has no curl, so the check speaks HTTP through bash.
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=3 \
    CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/6275 && printf "GET /health/live HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n" >&3 && head -1 <&3 | grep -q " 200 "'
# The launcher execs java, so `docker stop` (SIGTERM) reaches the app and it shuts down gracefully.
ENTRYPOINT ["/app/bin/shelf"]
# marlin:generated 6545d9f4b143358a (rerun `marlin add` to update; edit and it's kept)
