FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /src
COPY backend/support-core/ ./
RUN chmod +x mvnw \
    && ./mvnw -B -ntp -DskipTests package \
    && cp target/support-core-*.jar /tmp/support-core.jar

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --create-home app
WORKDIR /app
COPY --from=build /tmp/support-core.jar /app/support-core.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/support-core.jar"]
