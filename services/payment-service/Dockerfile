# Build context is the repository root (the service inherits the parent POM):
#   docker build -f services/payment-service/Dockerfile .

# Build stage
FROM maven:3.9.9-eclipse-temurin-21 AS builder

WORKDIR /build
# Maven needs the POM of every module the parent lists, even when only one is built.
COPY pom.xml .
COPY services/payment-service/pom.xml services/payment-service/pom.xml
COPY services/ledger-service/pom.xml services/ledger-service/pom.xml
RUN mvn -B -q -pl services/payment-service -am dependency:go-offline

COPY services/payment-service/src services/payment-service/src
RUN mvn -B -q -pl services/payment-service -am package -DskipTests

# Runtime stage
FROM eclipse-temurin:21-jre-alpine

# Kafka's snappy and zstd codecs load glibc-linked native libraries, and Alpine uses musl. Without this,
# a consumer fails with UnsatisfiedLinkError on the first compressed record it fetches.
RUN apk add --no-cache libc6-compat libstdc++

WORKDIR /app
COPY --from=builder /build/services/payment-service/target/payment-service-*.jar app.jar

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "app.jar"]
