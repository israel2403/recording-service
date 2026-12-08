FROM eclipse-temurin:25-jre-noble
WORKDIR /app
RUN groupadd --gid 10001 app && useradd --uid 10001 --gid app --no-create-home app \
 && mkdir -p /var/lib/recordings && chown 10001:10001 /var/lib/recordings
COPY --chown=10001:10001 build/libs/recording-service.jar /app/application.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/application.jar"]
