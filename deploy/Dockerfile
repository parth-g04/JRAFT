# Builds the server module once; the same image runs KV nodes (ServerMain) and the proxy host (ProxyMain).
FROM gradle:8.14.3-jdk21 AS build
WORKDIR /src
COPY . .
RUN gradle --no-daemon -q :server:installDist

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/server/build/install/server /app
ENTRYPOINT ["/app/bin/server"]
