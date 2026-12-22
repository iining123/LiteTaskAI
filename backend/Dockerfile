ARG SERVICE_NAME

FROM maven:3.9.9-eclipse-temurin-21 AS build
ARG SERVICE_NAME
WORKDIR /workspace

COPY pom.xml ./
COPY common-core ./common-core
COPY common-web ./common-web
COPY common-security ./common-security
COPY common-db ./common-db
COPY common-redis ./common-redis
COPY common-mq ./common-mq
COPY common-file ./common-file
COPY common-ai ./common-ai
COPY gateway-service ./gateway-service
COPY identity-service ./identity-service
COPY core-service ./core-service
COPY infra-service ./infra-service
COPY ai-service ./ai-service
COPY retention-e2e ./retention-e2e

RUN mvn -pl "${SERVICE_NAME}" -am -DskipTests package

FROM eclipse-temurin:21-jre-jammy
ARG SERVICE_NAME
ENV JAVA_OPTS="" \
    TZ=Australia/Sydney
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates tzdata \
    && rm -rf /var/lib/apt/lists/*

COPY --from=build /workspace/${SERVICE_NAME}/target/${SERVICE_NAME}-1.0.0-SNAPSHOT.jar /app/app.jar

EXPOSE 8080 8081 8082 8083 8084
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar /app/app.jar"]
