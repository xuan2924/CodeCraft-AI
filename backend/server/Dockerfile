FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /build
COPY backend/proto /build/backend/proto
COPY backend/server/pom.xml /build/backend/server/
COPY backend/server/checkstyle.xml /build/backend/server/
COPY backend/server/src /build/backend/server/src
WORKDIR /build/backend/server
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre-jammy
RUN useradd -m -u 10001 app
WORKDIR /app
COPY --from=builder /build/backend/server/target/server-*.jar /app/server.jar
COPY problems /app/problems
USER 10001:10001
ENV PROBLEMS_DIR=/app/problems
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/server.jar"]
