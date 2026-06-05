# Base images come from AWS ECR Public's mirror of Docker Official Images, NOT Docker Hub:
# this host kept hitting Docker Hub's anonymous pull-rate-limit (429) on every deploy because
# Coolify's image cleanup prunes the build-stage bases between builds, so each build re-pulls
# them. public.ecr.aws/docker/library/* mirrors docker.io/library/* with no rate limit + no auth.
FROM public.ecr.aws/docker/library/eclipse-temurin:17-jdk-alpine AS build
WORKDIR /src
COPY . .
# Build-image-only memory caps. The 4GB deploy host (NO swap) runs the app JVM + Postgres + Coolify while this
# builds, so the dev-sized gradle.properties (org.gradle.jvmargs=-Xmx4g + a 2g Kotlin daemon, parallel) can
# OOM-wedge the host on a cold rebuild (C.P1 incident, 2026-06-03). Override to ONE bounded JVM — in-process
# Kotlin (no separate daemon), serial, capped heap — sized to fit the ~2.8GB free alongside the running app.
# Appended last so it overrides the committed values; the committed gradle.properties (local dev) is untouched.
RUN printf '%s\n' \
      'org.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=384m -Dfile.encoding=UTF-8' \
      'org.gradle.parallel=false' \
      'org.gradle.configuration-cache.parallel=false' \
      'org.gradle.workers.max=1' \
      'kotlin.compiler.execution.strategy=in-process' \
      >> gradle.properties \
 && ./gradlew --no-daemon :app:installDist

FROM public.ecr.aws/docker/library/eclipse-temurin:17-jre-alpine
RUN apk add --no-cache curl
# Phase 3c-telemetry: pre-create log + reports directories so first-boot doesn't
# race the workers. Both are bind-mounted in docker-compose.yml.
RUN mkdir -p /var/log/marketdump /app/reports
WORKDIR /opt/marketdump
COPY --from=build /src/app/build/install/app /opt/marketdump
EXPOSE 8081
VOLUME ["/var/log/marketdump", "/app/reports"]
# Loop 20: cheap OOM insurance — dump the heap to the mounted reports volume on OutOfMemoryError. The
# runtime is JRE-only (no jmap), so this is the only way to capture a heap on OOM; /threaddump covers
# live stacks. JAVA_TOOL_OPTIONS is auto-picked-up by the JVM the bin/app start script launches.
ENV JAVA_TOOL_OPTIONS="-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/reports"
# Loop 20: healthcheck targets /workerz (worker-staleness only) instead of the shallow /healthz, so a
# silently-wedged worker shows unhealthy. Container RESTART is driven by the in-process watchdog's
# exitProcess(1); this healthcheck is the visibility/secondary signal. start-period covers boot until
# every worker has recorded its start heartbeat.
HEALTHCHECK --interval=30s --timeout=5s --start-period=90s --retries=3 \
  CMD curl -fsS http://localhost:8081/workerz || exit 1
ENTRYPOINT ["/opt/marketdump/bin/app"]
