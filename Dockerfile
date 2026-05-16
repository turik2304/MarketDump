FROM eclipse-temurin:17-jdk-alpine AS build
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon :app:installDist

FROM eclipse-temurin:17-jre-alpine
RUN apk add --no-cache wget
# Phase 3c-telemetry: pre-create log + reports directories so first-boot doesn't
# race the workers. Both are bind-mounted in docker-compose.yml.
RUN mkdir -p /var/log/marketdump /app/reports
WORKDIR /opt/marketdump
COPY --from=build /src/app/build/install/app /opt/marketdump
EXPOSE 8081
VOLUME ["/var/log/marketdump", "/app/reports"]
ENTRYPOINT ["/opt/marketdump/bin/app"]
