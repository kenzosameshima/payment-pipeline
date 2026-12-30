# Build context is the repository root (the module inherits the parent POM):
#   docker build -f services/provider-simulator/Dockerfile .

FROM maven:3.9.9-eclipse-temurin-21 AS builder

WORKDIR /build
# Maven needs the POM of every module the parent lists, even when only one is built.
COPY pom.xml .
COPY libs/observability/pom.xml libs/observability/pom.xml
COPY libs/messaging/pom.xml libs/messaging/pom.xml
COPY libs/http-security/pom.xml libs/http-security/pom.xml
COPY services/provider-simulator/pom.xml services/provider-simulator/pom.xml
COPY services/payment-service/pom.xml services/payment-service/pom.xml
COPY services/ledger-service/pom.xml services/ledger-service/pom.xml
COPY services/inventory-service/pom.xml services/inventory-service/pom.xml
COPY services/order-service/pom.xml services/order-service/pom.xml
COPY tools/reconciliation/pom.xml tools/reconciliation/pom.xml
COPY tests/system/pom.xml tests/system/pom.xml
COPY services/provider-simulator/src services/provider-simulator/src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -pl services/provider-simulator package -DskipTests

FROM eclipse-temurin:21-jre-alpine AS runtime

# The base image is rebuilt less often than Alpine fixes its packages, so they are upgraded here.
RUN apk upgrade --no-cache

WORKDIR /app
COPY --from=builder /build/services/provider-simulator/target/provider-simulator-*-exec.jar app.jar

RUN addgroup -S app && adduser -S -G app app
USER app

EXPOSE 8090

ENTRYPOINT ["java", "-jar", "app.jar"]
