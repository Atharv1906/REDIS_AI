FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --create-home --uid 10001 cache
COPY --from=build /src/target/cache-1.0.0.jar /app/cache.jar
COPY --from=build /src/target/libs /app/libs
USER cache
EXPOSE 6379
CMD ["java", "-cp", "/app/cache.jar:/app/libs/*", "cache.Main", "--host", "0.0.0.0"]
