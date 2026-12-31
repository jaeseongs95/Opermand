# syntax=docker/dockerfile:1
# Opermand Java 25 production container image
FROM eclipse-temurin:25-jdk-jammy@sha256:43d6f1775a0660b561c1c42edfdf8538a89672a040961acb3730c3ccc53c53de AS build
WORKDIR /src
COPY java /src/java
RUN --mount=type=cache,target=/root/.gradle/caches \
    --mount=type=cache,target=/root/.gradle/wrapper \
    cd /src/java && chmod +x ./gradlew && ./gradlew --no-daemon --console=plain :opermand-server:bootJar

FROM eclipse-temurin:25-jre-jammy@sha256:1c6798886da1ae157e6c751cedb80eacf15d883e651ffe9acdcc534c19f482de
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends curl ca-certificates && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 opermand \
    && useradd --uid 10001 --gid 10001 --home-dir /var/lib/opermand --create-home --shell /usr/sbin/nologin opermand \
    && chmod 0700 /var/lib/opermand
COPY --from=build --chown=0:0 --chmod=0444 /src/java/opermand-server/build/libs/opermand-server.jar /opt/opermand/opermand-server.jar
WORKDIR /opt/opermand
ENV HOME=/var/lib/opermand \
    BRIDGE_DATA_DIR=/var/lib/opermand \
    BRIDGE_UI_ENABLED=false
USER 10001:10001
EXPOSE 39124 39125
HEALTHCHECK --interval=10s --timeout=5s --start-period=20s --retries=3 CMD ["curl", "-fsS", "http://127.0.0.1:39124/health"]
ENTRYPOINT ["java", "-jar", "/opt/opermand/opermand-server.jar"]
