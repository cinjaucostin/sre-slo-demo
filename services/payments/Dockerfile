# Etapa 1: build cu Maven (nu e nevoie de Maven instalat local)
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /src
COPY pom.xml .
COPY src src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q package -DskipTests

# Etapa 2: imagine de runtime, doar cu JRE
FROM eclipse-temurin:25-jre
# curl e folosit de healthcheck-ul din docker-compose
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/target/app.jar app.jar
USER 65534
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
