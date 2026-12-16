# Build context: project/
FROM maven:3.9.11-eclipse-temurin-17 AS build
WORKDIR /workspace
COPY pom.xml /workspace/pom.xml
COPY studio-observability/pom.xml /workspace/studio-observability/pom.xml
COPY studio-observability/src/main /workspace/studio-observability/src/main
RUN mvn -B -ntp -f studio-observability/pom.xml -Dmaven.test.skip=true package

FROM eclipse-temurin:17-jre
RUN useradd --uid 10001 --create-home --shell /usr/sbin/nologin studio
WORKDIR /app
COPY --from=build /workspace/studio-observability/target/studio-observability-0.1.0.jar /app/studio-observability.jar
USER 10001
EXPOSE 18116
ENV STUDIO_ENV=production
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-jar", "/app/studio-observability.jar"]
