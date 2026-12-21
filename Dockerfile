# Build image app: ./gradlew bootJar trước, rồi docker compose --profile app up --build
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY build/libs/ticketing-platform-*-SNAPSHOT.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
