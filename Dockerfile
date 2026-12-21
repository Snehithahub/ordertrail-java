FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml ./
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
RUN useradd --uid 10001 --create-home app
COPY --from=build /src/target/ordertrail.jar /app/ordertrail.jar
USER app
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s CMD curl -fs "http://127.0.0.1:${SERVER_PORT}/health" || exit 1
ENV SERVER_PORT=8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/ordertrail.jar"]
