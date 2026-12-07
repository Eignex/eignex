# syntax=docker/dockerfile:1

# The distribution is platform-independent bytecode, so compile once on the build host
# and copy it into each target platform's runtime image.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk AS build
WORKDIR /src

# Resolve the wrapper and dependencies before copying sources so they stay cached.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon dependencies > /dev/null

COPY src src
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon installDist

FROM eclipse-temurin:25-jre
LABEL org.opencontainers.image.title="eignex" \
      org.opencontainers.image.source="https://github.com/Eignex/eignex" \
      org.opencontainers.image.description="HTTP API for statistics, constrained decisions, and learning from outcomes." \
      org.opencontainers.image.licenses="Apache-2.0"
RUN useradd --system --no-create-home eignex
COPY --from=build /src/build/install/eignex-server /opt/eignex-server
USER eignex
ENV EIGNEX_SERVER_HOST=0.0.0.0 \
    EIGNEX_SERVER_PORT=8080
EXPOSE 8080
ENTRYPOINT ["/opt/eignex-server/bin/eignex-server"]
