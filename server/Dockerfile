FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
COPY build/libs/server-app.jar app.jar
EXPOSE 8085
ENTRYPOINT ["java", "-jar", "app.jar"]
