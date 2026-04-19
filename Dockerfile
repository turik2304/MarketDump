FROM eclipse-temurin:17-jdk-alpine AS build
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon :app:installDist

FROM eclipse-temurin:17-jre-alpine
RUN apk add --no-cache wget
WORKDIR /opt/marketdump
COPY --from=build /src/app/build/install/app /opt/marketdump
EXPOSE 8081
ENTRYPOINT ["/opt/marketdump/bin/app"]
