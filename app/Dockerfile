# Trial Conduct chat: one container, embedded ArcadeDB inside the Java process.
# Build from the project root (the rules in core/cypher, the core submodule, are packaged into the jar):
#   docker build -f app/Dockerfile -t trial-conduct-chat .
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY app/pom.xml app/pom.xml
RUN cd app && mvn -q -B dependency:go-offline
COPY core/cypher/checks.cypher core/cypher/checks-keys.cypher core/cypher/
COPY core/amendments/impact.cypher core/amendments/
COPY app/src app/src
RUN cd app && mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre
# Python runs the importers in the core (New study): the app starts importer/import_study.py as a subprocess
RUN apt-get update && apt-get install -y --no-install-recommends python3 python3-venv && rm -rf /var/lib/apt/lists/* \
    && python3 -m venv /opt/py && /opt/py/bin/pip install --no-cache-dir rdflib pyyaml
RUN useradd --system --create-home --home-dir /opt/trial-conduct-chat appuser && mkdir /data && chown appuser /data
WORKDIR /opt/trial-conduct-chat
COPY --from=build /src/app/target/lib ./lib
COPY --from=build /src/app/target/open-ct-chat.jar ./
COPY core ./core
COPY app/importer ./importer
# Amendment What-If records the core commit with each run; the image has no git, so pass it in:
#   docker build --build-arg CT_CORE_COMMIT=$(git -C core rev-parse --short=12 HEAD) ...
ARG CT_CORE_COMMIT=unknown
ENV CT_CORE_COMMIT=${CT_CORE_COMMIT}
ENV CT_PYTHON=/opt/py/bin/python CT_CORE_DIR=/opt/trial-conduct-chat/core CT_IMPORTER=/opt/trial-conduct-chat/importer/import_study.py
USER appuser
ENV DATA_DIR=/data PORT=3000
VOLUME /data
EXPOSE 3000
CMD ["java", "-XX:MaxRAMPercentage=60", "-jar", "open-ct-chat.jar"]
