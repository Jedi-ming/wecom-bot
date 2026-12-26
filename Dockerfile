# syntax=docker/dockerfile:1
FROM maven:3.9.9-eclipse-temurin-8 AS build
WORKDIR /build
COPY pom.xml ./
RUN mvn -B dependency:go-offline
COPY src ./src
RUN mvn -B clean package -DskipTests

FROM eclipse-temurin:8-jre
# ToolProcess supervises MCP child processes with /usr/bin/perl. Node/npx is optional for MySQL MCP scripts.
RUN apt-get update \
    && apt-get install -y --no-install-recommends perl curl ca-certificates nodejs npm tzdata \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -r bot && useradd -r -g bot -d /app -s /usr/sbin/nologin bot
ENV TZ=Asia/Shanghai
WORKDIR /app
COPY --from=build /build/target/wecom-bot-1.0.0.jar /app/app.jar
COPY scripts /app/scripts
RUN chmod +x /app/scripts/*.sh
USER bot
EXPOSE 18092 18099
# Default is safe: without credentials the app refuses to start real channels unless SPRING_PROFILES_ACTIVE=demo.
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
