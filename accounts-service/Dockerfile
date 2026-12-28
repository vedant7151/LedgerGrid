# --- build stage: use Google Maven Central mirror to avoid Render shared-IP 429 rate limits ---
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /app
RUN printf '<settings><mirrors><mirror><id>google-maven-central</id><mirrorOf>central</mirrorOf><url>https://maven-central.storage-download.googleapis.com/maven2/</url></mirror></mirrors></settings>' > /tmp/settings.xml
COPY pom.xml ./
COPY src src
RUN mvn -B -s /tmp/settings.xml -Dmaven.artifact.threads=2 package -DskipTests

# --- run stage: non-root slim JRE with container-aware JVM flags ---
FROM eclipse-temurin:21-jre
RUN groupadd --system appgroup && useradd --system --gid appgroup --no-create-home appuser
WORKDIR /app
COPY --from=build --chown=appuser:appgroup /app/target/*.jar app.jar
USER appuser

ENV PORT=8081
ENV JAVA_TOOL_OPTIONS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -Djava.security.egd=file:/dev/./urandom"
EXPOSE 8081

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD curl -fsS "http://127.0.0.1:${PORT}/actuator/health" || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
