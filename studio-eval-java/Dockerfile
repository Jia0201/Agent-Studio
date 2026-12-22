# Build context: project/
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY studio-contracts/schemas/evaluation-agent.v1.schema.json ./studio-contracts/schemas/
COPY studio-eval-java/pom.xml ./studio-eval-java/pom.xml
COPY studio-eval-java/src/main ./studio-eval-java/src/main
RUN mvn -B -ntp -f studio-eval-java/pom.xml -Dmaven.test.skip=true package

FROM eclipse-temurin:21.0.9_10-jre-jammy
WORKDIR /opt/studio
RUN useradd --uid 10001 --no-create-home --shell /usr/sbin/nologin studio \
    && mkdir -p /var/lib/studio/eval \
    && chown -R 10001:10001 /opt/studio /var/lib/studio/eval
COPY --from=build /workspace/studio-eval-java/target/studio-eval-java-0.1.0.jar /opt/studio/studio-eval.jar
USER 10001:10001
EXPOSE 18117
ENV STUDIO_ENV=production
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-jar", "/opt/studio/studio-eval.jar"]
