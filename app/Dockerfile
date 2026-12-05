# Trial Conduct chat: one container, embedded ArcadeDB inside the Java process.
# Build from the project root (the rules in core/cypher, the core submodule, are packaged into the jar):
#   docker build -f app/Dockerfile -t trial-conduct-chat .
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY app/pom.xml app/pom.xml
RUN cd app && mvn -q -B dependency:go-offline
COPY core/cypher/checks.cypher core/cypher/checks-keys.cypher core/cypher/
COPY app/src app/src
RUN cd app && mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre
RUN useradd --system --create-home --home-dir /opt/trial-conduct-chat appuser && mkdir /data && chown appuser /data
WORKDIR /opt/trial-conduct-chat
COPY --from=build /src/app/target/lib ./lib
COPY --from=build /src/app/target/open-ct-chat.jar ./
USER appuser
ENV DATA_DIR=/data PORT=3000
VOLUME /data
EXPOSE 3000
CMD ["java", "-XX:MaxRAMPercentage=60", "-jar", "open-ct-chat.jar"]
