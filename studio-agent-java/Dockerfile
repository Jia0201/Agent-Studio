# Build from project/. Choose runtime, control, scheduler, gateway, or dataplane.
FROM python:3.12.14-bookworm AS source
COPY studio-agent-java/components.lock.json /lock/components.lock.json
COPY studio-agent-java/patches /lock/patches
COPY studio-agent-java/docker/checkout.py /checkout.py
RUN python /checkout.py /lock/components.lock.json /upstream

FROM node:24.18.0-bookworm-slim AS console
WORKDIR /src/agentscope-service/frontend
COPY --from=source /upstream/agentscope-service/frontend ./
RUN npm ci && npm run build

FROM golang:1.26.10-bookworm AS go-build
WORKDIR /src
COPY --from=source /upstream/agentscope-service/aistio ./
RUN --mount=type=cache,target=/go/pkg/mod CGO_ENABLED=0 go build -mod=readonly -trimpath -ldflags="-s -w" -o /aistiod ./cmd/aistiod

FROM debian:bookworm-slim AS control
COPY --chmod=0555 studio-agent-java/docker/entrypoint.sh /entrypoint
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates && rm -rf /var/lib/apt/lists/* && mkdir -p /data/artifacts /data/workspaces && chown -R 10001:10001 /data
COPY --from=go-build /aistiod /usr/local/bin/aistiod
COPY --from=console /src/agentscope-service/aistio/ui /ui
ENV AISTIO_STATIC_DIR=/ui AISTIO_WORKSPACE_ROOT=/data/workspaces AISTIO_ARTIFACT_ROOT=/data/artifacts AISTIO_HTTP_BIND=0.0.0.0:18101
USER 10001:10001
EXPOSE 18101
ENTRYPOINT ["/entrypoint","control","aistiod","--storage-driver=postgres","--log-format=json"]

FROM maven:3.9.11-eclipse-temurin-21 AS studio-inputs
WORKDIR /studio
COPY pom.xml /studio/pom.xml
COPY studio-deploy/application.yaml /studio/studio-deploy/application.yaml
COPY studio-contracts/pom.xml /studio/studio-contracts/pom.xml
COPY studio-contracts/schemas /studio/studio-contracts/schemas
COPY studio-contracts/src/main /studio/studio-contracts/src/main
COPY studio-agent-java/pom.xml /studio/studio-agent-java/pom.xml
COPY studio-agent-java/src/main /studio/studio-agent-java/src/main

# Default gateway uses published Maven artifacts, independent of legacy service builds.
FROM studio-inputs AS runtime-build
RUN --mount=type=cache,id=studio-runtime-central,target=/root/.m2 \
    mvn -B -ntp -N install && \
    mvn -B -ntp -f studio-contracts/pom.xml -Dmaven.test.skip=true install && \
    mvn -B -ntp -f studio-agent-java/pom.xml -Dmaven.test.skip=true package

FROM studio-inputs AS java-build
WORKDIR /upstream
COPY --from=source /upstream ./
# Preserve the locked Studio patches in the two patched Java modules. Check upstream formatting elsewhere.
RUN --mount=type=cache,id=studio-legacy-agentscope,target=/root/.m2 mvn -B -ntp -am \
    -pl agentscope-service/service-gateway,agentscope-service/service-dataplane,agentscope-service/service-scheduler,agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai \
    '-DspotlessFiles=^(?!.*(agentscope-harness|service-dataplane)/).*' \
    -Dmaven.test.skip=true -Dgpg.skip=true -Dmaven.javadoc.skip=true install && \
    mvn -B -ntp -f /studio/pom.xml -N install && \
    mvn -B -ntp -f /studio/studio-contracts/pom.xml -Dmaven.test.skip=true install && \
    mvn -B -ntp -f /studio/studio-agent-java/pom.xml -Dmaven.test.skip=true package

FROM eclipse-temurin:21.0.9_10-jre-jammy AS java-runtime
COPY --chmod=0555 studio-agent-java/docker/entrypoint.sh /entrypoint
RUN mkdir -p /data/workspaces /data/artifacts /opt/studio/.local/logs/runtime && chown -R 10001:10001 /data /opt/studio/.local
ENV BUILDER_WORKSPACE_ROOT=/data/workspaces BUILDER_JPA_DDL_AUTO=validate
USER 10001:10001
WORKDIR /opt/studio

FROM java-runtime AS scheduler
COPY --from=java-build /upstream/agentscope-service/service-scheduler/target/service-scheduler-2.0.5.jar ./app.jar
ENV BUILDER_SCHEDULER_PORT=18103
EXPOSE 18103
ENTRYPOINT ["/entrypoint","scheduler","java","-jar","app.jar"]

FROM java-runtime AS gateway
COPY --from=java-build /upstream/agentscope-service/service-gateway/target/service-gateway-2.0.5.jar ./app.jar
ENV BUILDER_GATEWAY_PORT=18104
EXPOSE 18104
ENTRYPOINT ["/entrypoint","gateway","java","-jar","app.jar"]

FROM java-runtime AS dataplane
COPY --from=java-build /studio/studio-agent-java/target/studio-agent-java-0.1.0.jar ./extensions/studio-agent.jar
COPY --from=java-build /studio/studio-agent-java/target/extensions/jtokkit-*.jar ./extensions/
COPY --from=java-build /studio/studio-agent-java/target/extensions/studio-contracts-0.1.0.jar ./extensions/contracts.jar
COPY --from=java-build /studio/studio-agent-java/target/extensions/agentscope-extensions-model-openai-2.0.5.jar ./extensions/openai.jar
COPY --from=java-build /upstream/agentscope-service/service-dataplane/target/service-dataplane-2.0.5.jar ./app.jar
ENV STUDIO_ENV=production BUILDER_DATA_PORT=18102
EXPOSE 18102
ENTRYPOINT ["/entrypoint","dataplane","java","-Dloader.path=/opt/studio/extensions/","-cp","app.jar","org.springframework.boot.loader.launch.PropertiesLauncher"]

FROM node:24.18.0-bookworm-slim AS pi-sdk
WORKDIR /opt/studio/pi-native
COPY studio-agent-java/pi-native/package.json studio-agent-java/pi-native/package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund
COPY studio-agent-java/pi-native/worker.mjs studio-agent-java/pi-native/session.mjs ./

FROM python:3.12.14-bookworm AS runtime-notices
WORKDIR /studio
COPY LICENSE NOTICE THIRD_PARTY_NOTICES.md ./
COPY studio-agent-java/distribution ./studio-agent-java/distribution
COPY --from=runtime-build /studio/studio-agent-java/target/runtime-libs ./studio-agent-java/target/runtime-libs
COPY --from=pi-sdk /opt/studio/pi-native ./studio-agent-java/pi-native
COPY --from=pi-sdk /usr/local/LICENSE ./node-license.txt
RUN python studio-agent-java/distribution/assemble.py --node-license node-license.txt

FROM java-runtime AS runtime
COPY --from=pi-sdk /usr/local/bin/node /usr/local/bin/node
COPY --from=pi-sdk /opt/studio/pi-native ./pi-native
ENV STUDIO_PI_NODE=/usr/local/bin/node STUDIO_PI_SDK_DIR=/opt/studio/pi-native
COPY --from=runtime-build /studio/studio-agent-java/target/studio-agent-java-0.1.0.jar ./studio-agent-java.jar
COPY --from=runtime-build /studio/studio-agent-java/target/runtime-libs ./runtime-libs
COPY --from=runtime-notices /studio/studio-agent-java/target/notices ./notices
ENV STUDIO_ENV=production STUDIO_AGENT_RUNTIME_HOST=0.0.0.0
ENTRYPOINT ["/entrypoint","runtime","java","-cp","/opt/studio/studio-agent-java.jar:/opt/studio/runtime-libs/*","io.agentstudio.agent.runtime.gateway.AgentRuntimeMain"]
