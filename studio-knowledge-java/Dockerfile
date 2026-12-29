# Build context: project/
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY studio-deploy/application.yaml studio-deploy/application.yaml
COPY studio-contracts/pom.xml studio-contracts/pom.xml
COPY studio-model-gateway/pom.xml studio-model-gateway/pom.xml
COPY studio-mcp/pom.xml studio-mcp/pom.xml
COPY studio-platform-java/pom.xml studio-platform-java/pom.xml
COPY studio-agent-java/pom.xml studio-agent-java/pom.xml
COPY studio-eval-java/pom.xml studio-eval-java/pom.xml
COPY studio-knowledge-java/pom.xml studio-knowledge-java/pom.xml
COPY studio-observability/pom.xml studio-observability/pom.xml
COPY studio-contracts/src/main studio-contracts/src/main
COPY studio-contracts/schemas studio-contracts/schemas
COPY studio-knowledge-java/src/main studio-knowledge-java/src/main
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -pl studio-knowledge-java -am -Dmaven.test.skip=true package && \
    artifact="$(find studio-knowledge-java/target -maxdepth 1 -type f -name 'studio-knowledge-java-*.jar' \
        ! -name '*-fixtures.jar' ! -name '*-tests.jar')" && \
    test -f "$artifact" && cp "$artifact" /workspace/studio-knowledge.jar

FROM eclipse-temurin:21.0.9_10-jre-jammy
WORKDIR /opt/studio
ENV STUDIO_ENV=production
RUN useradd --uid 10001 --no-create-home --shell /usr/sbin/nologin studio
COPY --from=build /workspace/studio-knowledge.jar /opt/studio/studio-knowledge.jar
USER 10001:10001
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-jar", "/opt/studio/studio-knowledge.jar"]
