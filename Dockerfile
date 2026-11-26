# Builds the workflow engine from source, so a fresh clone needs only Docker.
# One image, several roles: the command picks one (server, worker, db migrate). See docker-compose.yml.

# --- build: compile and package the jar (tests need Docker themselves, so they run outside the image build) ---
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /build
# Dependencies first, in their own layer, so changing source code doesn't download them again.
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
COPY samples ./samples
RUN mvn -B -q package -DskipTests

# --- runtime: just a JRE and the jar, running as an unprivileged user ---
FROM eclipse-temurin:21.0.8_9-jre
RUN useradd --system --no-create-home --shell /usr/sbin/nologin workflow
WORKDIR /app
COPY --from=build /build/target/workflow-engine.jar ./workflow-engine.jar
COPY config.yml ./config.yml
USER workflow
EXPOSE 8080 8081
ENTRYPOINT ["java", "-jar", "/app/workflow-engine.jar"]
CMD ["server", "/app/config.yml"]
