# syntax=docker/dockerfile:1
# Builds the Spring Boot jar with the Maven wrapper, then runs it on a JRE as a non-root user.
# Build context is the repository root: docker build -f backend/Dockerfile .
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY backend/pom.xml backend/pom.xml
COPY devstack/pom.xml devstack/pom.xml
RUN chmod +x mvnw && ./mvnw -B -q -pl backend -am dependency:go-offline -DskipTests || true
COPY backend/src backend/src
RUN ./mvnw -B -q -pl backend -am package -DskipTests

FROM eclipse-temurin:21-jre
RUN groupadd --system ledger && useradd --system --gid ledger --home /app ledger
WORKDIR /app
COPY --from=build /src/backend/target/ledger.jar /app/ledger.jar
USER ledger
ENV LEDGER_PORT=8817 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8817
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=6 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/${LEDGER_PORT} && printf 'GET /actuator/health/readiness HTTP/1.0\\r\\n\\r\\n' >&3 && grep -q UP <&3"]
ENTRYPOINT ["java", "-jar", "/app/ledger.jar"]
