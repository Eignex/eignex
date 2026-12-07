# syntax=docker/dockerfile:1

FROM eclipse-temurin:25-jdk AS build
WORKDIR /src

# Resolve the wrapper and dependencies before copying sources so they stay cached.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon dependencies > /dev/null

COPY src src
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon installDist

FROM eclipse-temurin:25-jre
RUN useradd --system --no-create-home eignex
COPY --from=build /src/build/install/eignex-server /opt/eignex-server
USER eignex
ENV EIGNEX_SERVER_HOST=0.0.0.0 \
    EIGNEX_SERVER_PORT=8080
EXPOSE 8080
ENTRYPOINT ["/opt/eignex-server/bin/eignex-server"]
