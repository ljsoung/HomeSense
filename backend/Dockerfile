# jar는 CI가 먼저 만든다(./gradlew build). RUN이 없어 amd64/arm64 이미지를 에뮬레이션 없이 함께 만든다.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --chown=10001:10001 build/libs/*-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
