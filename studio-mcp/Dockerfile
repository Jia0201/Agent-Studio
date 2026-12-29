# Build context: repository root (project/).
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml ./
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
COPY studio-mcp/src/main studio-mcp/src/main
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -pl studio-mcp -am -Dmaven.test.skip=true package

FROM eclipse-temurin:21.0.9_10-jre-jammy
WORKDIR /opt/studio
RUN mkdir -p /var/lib/studio && chown 10001:10001 /var/lib/studio
COPY --from=build /src/studio-mcp/target/studio-mcp-0.1.0.jar ./app.jar
ENV STUDIO_ENV=production STUDIO_MCP_BIND_ADDRESS=0.0.0.0
USER 10001:10001
EXPOSE 18105
ENTRYPOINT ["java","-jar","/opt/studio/app.jar"]
