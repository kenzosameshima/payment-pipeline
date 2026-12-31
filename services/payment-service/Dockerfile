# Build context is the repository root (the service inherits the parent POM):
#   docker build -f services/payment-service/Dockerfile .

# Build stage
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
COPY libs/observability/src libs/observability/src
COPY libs/messaging/src libs/messaging/src
COPY libs/http-security/src libs/http-security/src
# A test dependency; skipping the tests still compiles them.
COPY services/provider-simulator/src services/provider-simulator/src
COPY services/payment-service/src services/payment-service/src
# The Maven repository is a BuildKit cache mount: dependencies download once, and a slow or failed
# download does not start over on the next build. (A separate dependency:go-offline step is not needed,
# and it resolves more than the build uses.)
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -pl services/payment-service -am package -DskipTests

# Runtime stage
FROM eclipse-temurin:21-jre-alpine AS runtime

# Kafka's snappy and zstd codecs load glibc-linked native libraries, and Alpine uses musl. Without this,
# a consumer fails with UnsatisfiedLinkError on the first compressed record it fetches.
# The base image is rebuilt less often than Alpine fixes its packages, so they are upgraded here.
RUN apk upgrade --no-cache && apk add --no-cache libc6-compat libstdc++

WORKDIR /app
COPY --from=builder /build/services/payment-service/target/payment-service-*.jar app.jar

# Run as an unprivileged user, so a flaw in the service does not hand an attacker root in the container.
RUN addgroup -S app && adduser -S -G app app
USER app

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "app.jar"]
