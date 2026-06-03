FROM eclipse-temurin:17-jdk-alpine AS build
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

FROM eclipse-temurin:17-jre-alpine
RUN apk add --no-cache curl
# Phase 3c-telemetry: pre-create log + reports directories so first-boot doesn't
# race the workers. Both are bind-mounted in docker-compose.yml.
RUN mkdir -p /var/log/marketdump /app/reports
WORKDIR /opt/marketdump
COPY --from=build /src/app/build/install/app /opt/marketdump
EXPOSE 8081
VOLUME ["/var/log/marketdump", "/app/reports"]
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD curl -fsS http://localhost:8081/healthz || exit 1
ENTRYPOINT ["/opt/marketdump/bin/app"]
