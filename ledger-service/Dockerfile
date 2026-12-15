# Ledger image: docker build -t ledger-service .   (multi-stage: build with a JDK, run on a JRE)
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
# Dependencies first: this layer is cached until pom.xml changes, so code edits rebuild in seconds.
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -q dependency:go-offline
COPY src src
RUN ./mvnw -B -q -DskipTests package && cp target/ledger-service-*.jar /ledger.jar

FROM eclipse-temurin:21-jre
# curl only for the container healthcheck (GET /actuator/health).
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 ledger
COPY --from=build /ledger.jar /app/ledger.jar
USER ledger
EXPOSE 8080
# Config comes from the environment: LEDGER_DB_URL, POSTGRES_USER/PASSWORD, RISK_URL, LEDGER_TOKENS.
ENTRYPOINT ["java", "-Duser.timezone=UTC", "-jar", "/app/ledger.jar"]
