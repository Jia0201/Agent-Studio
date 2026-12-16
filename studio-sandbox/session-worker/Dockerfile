# The build context must be the clean Maven output directory named image/.
FROM eclipse-temurin:21.0.9_10-jre-jammy
WORKDIR /opt/studio
COPY worker.jar ./worker.jar
COPY lib/ ./lib/
USER 10001:10001
ENV HOME=/tmp
ENTRYPOINT ["/opt/java/openjdk/bin/java","-XX:ActiveProcessorCount=1","-Xmx256m","-Duser.home=/tmp","-cp","/opt/studio/worker.jar:/opt/studio/lib/*","io.agentstudio.sandbox.worker.ContainerProbe"]
