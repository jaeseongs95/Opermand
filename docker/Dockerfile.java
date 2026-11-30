# syntax=docker/dockerfile:1
# Opermand 3.0.0 Java 25 production container image (W6-SEC-01)
FROM eclipse-temurin:25-jdk-jammy AS build
WORKDIR /src
COPY java /src/java
RUN cd /src/java && ./gradlew --no-daemon --console=plain :opermand-server:bootJar

FROM eclipse-temurin:25-jre-jammy
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends curl ca-certificates && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 opermand \
    && useradd --uid 10001 --gid 10001 --home-dir /var/lib/opermand --create-home --shell /usr/sbin/nologin opermand
COPY --from=build --chown=10001:10001 /src/java/opermand-server/build/libs/opermand-server-*.jar /opt/opermand/opermand-server.jar
WORKDIR /opt/opermand
ENV HOME=/var/lib/opermand \
    BRIDGE_DATA_DIR=/var/lib/opermand \
    BRIDGE_UI_ENABLED=false
USER 10001:10001
EXPOSE 39124 39125
HEALTHCHECK --interval=10s --timeout=5s --start-period=20s --retries=3 CMD ["curl", "-fsS", "http://127.0.0.1:39124/health"]
ENTRYPOINT ["java", "-jar", "/opt/opermand/opermand-server.jar"]
