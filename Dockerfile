FROM eclipse-temurin:21-jdk-noble AS build
WORKDIR /build
COPY gradlew gradle.properties settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY src ./src
RUN sh ./gradlew --no-daemon installDist

FROM eclipse-temurin:21-jre-noble
RUN apt-get update \
    && apt-get install -y --no-install-recommends bubblewrap git nodejs npm \
    && npm install --global @openai/codex@0.167.0 \
    && npm cache clean --force \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 agents \
    && useradd --uid 10001 --gid agents --create-home agents \
    && install -d -m 0700 -o agents -g agents /home/agents/.codex /var/lib/agents

ENV HOME=/home/agents \
    CODEX_HOME=/home/agents/.codex
COPY --chown=agents:agents AGENTS.md ${CODEX_HOME}/AGENTS.md
WORKDIR /opt/agents
COPY --from=build /build/build/install/agents ./
USER agents
EXPOSE 8080
CMD ["/opt/agents/bin/agents"]
