FROM eclipse-temurin:21.0.13.1_2-jdk-noble AS build
# Without unzip the wrapper selects a tarball instead of the checksum-pinned ZIP.
RUN apt-get update && apt-get install -y --no-install-recommends unzip && \
    rm -rf /var/lib/apt/lists/*
WORKDIR /build
COPY --chmod=0755 mvnw ./
COPY .mvn/wrapper/maven-wrapper.properties .mvn/wrapper/
COPY pom.xml ./
COPY src/main/ src/main/
RUN ./mvnw -B -ntp -Dmaven.test.skip=true package && \
    java -Djarmode=tools -jar target/github-issue-triage-agent-0.0.1-SNAPSHOT.jar \
    extract --layers --destination /layers --application-filename application.jar

FROM eclipse-temurin:21.0.13.1_2-jre-noble
RUN apt-get update && apt-get install -y --no-install-recommends curl && \
    rm -rf /var/lib/apt/lists/* && \
    groupadd --gid 10001 triage && \
    useradd --uid 10001 --gid 10001 --no-create-home --home-dir /app --shell /usr/sbin/nologin triage
WORKDIR /app
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
USER 10001:10001
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
HEALTHCHECK --interval=10s --timeout=5s --start-period=90s --retries=6 \
    CMD case "$TRIAGE_RUNTIME_ROLE" in \
      api) curl --noproxy '*' -fsS --max-time 4 -o /dev/null "http://127.0.0.1:${MANAGEMENT_SERVER_PORT:-8081}/actuator/health/readiness" ;; \
      worker|executor) kill -0 1 ;; \
      *) exit 1 ;; esac
ENTRYPOINT ["java", "-jar", "application.jar"]
