# Build context is the repository root (the service inherits the parent POM):
#   docker build -f services/payment-service/Dockerfile .

# Build stage
FROM maven:3.9.9-eclipse-temurin-21 AS builder

WORKDIR /build
COPY pom.xml .
COPY services/payment-service/pom.xml services/payment-service/pom.xml
RUN mvn -B -q -pl services/payment-service -am dependency:go-offline

COPY services/payment-service/src services/payment-service/src
RUN mvn -B -q -pl services/payment-service -am package -DskipTests

# Runtime stage
FROM eclipse-temurin:21-jre-alpine

WORKDIR /app
COPY --from=builder /build/services/payment-service/target/payment-service-*.jar app.jar

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "app.jar"]
