# syntax=docker/dockerfile:1

# ---- Stage 1: Build ----
FROM gradle:8.7-jdk21 AS build
WORKDIR /home/gradle/src
COPY --chown=gradle:gradle . .
RUN gradle --no-daemon build

# ---- Stage 2: runtime ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /home/gradle/src/build/libs/event-log-generator-1.0.0.jar /app/app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
