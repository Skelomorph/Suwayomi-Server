# Tsumiru Server Mod — Docker build.
# Builds the modified jar and installs it into the matching official Suwayomi image.
# Base image digest matches the source baseline (upstream master c10e0a66 / preview v2.4.2539).
FROM eclipse-temurin:21-jdk AS build
RUN apt-get update && apt-get install -y --no-install-recommends git && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY . .
RUN git config --global --add safe.directory /src \
    && chmod +x gradlew \
    && ./gradlew :server:shadowJar --no-daemon -Dorg.gradle.jvmargs=-Xmx2g

FROM ghcr.io/suwayomi/suwayomi-server@sha256:cdd2876a0c04ec42f9edccc7d6532109cbae4189c08d6de2b7bbc2ce55981e0d
# The official image runs /home/suwayomi/startup/tachidesk_latest.jar;
# replace it with the jar built from this fork.
COPY --from=build /src/server/build/Suwayomi-Server-*.jar /home/suwayomi/startup/tachidesk_latest.jar
COPY config/server.conf /home/suwayomi/mod-default-server.conf
COPY --chmod=0755 docker/entrypoint.sh /home/suwayomi/mod-entrypoint.sh
LABEL org.opencontainers.image.title="Suwayomi Server Mod" \
      org.opencontainers.image.description="Unofficial Suwayomi Server mod with Tsumiru Mod integration, queue-visible hooks and optional archive-first restore" \
      org.opencontainers.image.source="https://github.com/Skelomorph/Suwayomi-Server"
CMD ["/home/suwayomi/mod-entrypoint.sh"]
