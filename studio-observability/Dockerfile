# Build context: project/
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY studio-contracts/pom.xml studio-contracts/pom.xml
COPY studio-model-gateway/pom.xml studio-model-gateway/pom.xml
COPY studio-mcp/pom.xml studio-mcp/pom.xml
COPY studio-platform-java/pom.xml studio-platform-java/pom.xml
COPY studio-agent-java/pom.xml studio-agent-java/pom.xml
COPY studio-eval-java/pom.xml studio-eval-java/pom.xml
COPY studio-knowledge-java/pom.xml studio-knowledge-java/pom.xml
COPY studio-observability/pom.xml studio-observability/pom.xml
COPY studio-observability/src/main studio-observability/src/main
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -pl studio-observability -am -Dmaven.test.skip=true package

FROM python:3.12.14-bookworm AS java-notices
WORKDIR /review
COPY LICENSE NOTICE THIRD_PARTY_NOTICES.md ./
COPY studio-deploy/release_java.py ./studio-deploy/
COPY studio-deploy/notices ./studio-deploy/notices
COPY studio-agent-java/distribution ./studio-agent-java/distribution
COPY --from=build /workspace/studio-observability/target/studio-observability-0.1.0.jar ./studio-observability/target/studio-observability-0.1.0.jar
RUN python studio-deploy/release_java.py --service studio-observability --output output/java-notices.zip

FROM eclipse-temurin:21.0.9_10-jre-jammy
RUN useradd --uid 10001 --create-home --shell /usr/sbin/nologin studio
WORKDIR /app
COPY --from=java-notices /review/output/java-notices.zip /opt/studio/notices/java-notices.zip
COPY --from=build /workspace/studio-observability/target/studio-observability-0.1.0.jar /app/studio-observability.jar
USER 10001
EXPOSE 18116
ENV STUDIO_ENV=production STUDIO_OBS_HOST=0.0.0.0
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-jar", "/app/studio-observability.jar"]
