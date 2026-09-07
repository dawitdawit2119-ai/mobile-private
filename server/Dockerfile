# Stage 1: Build application
FROM eclipse-temurin:17-jdk-alpine AS builder
WORKDIR /workspace
COPY gradle gradle
COPY gradlew .
COPY build.gradle.kts .
COPY settings.gradle.kts .
COPY repo repo
COPY server server
RUN ./gradlew :server:bootJar --no-daemon

# Stage 2: Runtime
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
COPY --from=builder /workspace/server/build/libs/server-app.jar app.jar
EXPOSE 8085
ENTRYPOINT ["java", "-jar", "app.jar"]

