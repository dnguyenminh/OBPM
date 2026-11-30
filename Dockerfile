FROM eclipse-temurin:21-jdk-alpine AS builder
WORKDIR /workspace
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY platform-core ./platform-core
COPY platform-exposer ./platform-exposer
COPY platform-flowable ./platform-flowable
COPY platform-connector ./platform-connector
COPY platform-app ./platform-app
RUN chmod +x gradlew && ./gradlew :platform-app:bootJar --no-daemon -x test

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S obpm && adduser -S obpm -G obpm
COPY --from=builder /workspace/platform-app/build/libs/*.jar app.jar
USER obpm
EXPOSE 8080
ENTRYPOINT ["java", "--enable-preview", "-XX:+UseZGC", "-XX:+ZGenerational", "-jar", "/app/app.jar"]
