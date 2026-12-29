# Use Eclipse Temurin OpenJDK 25 JRE as the base image (matches maven.compiler.release=25)
FROM eclipse-temurin:25-jre-alpine

# Install necessary packages
RUN apk add --no-cache bash curl tar

# Create app directory
WORKDIR /deployments

# Copy Quarkus fast-jar output in cacheable layers
COPY target/quarkus-app/lib/ /deployments/lib/
COPY target/quarkus-app/*.jar /deployments/
COPY target/quarkus-app/app/ /deployments/app/
COPY target/quarkus-app/quarkus/ /deployments/quarkus/

# Expose HTTP (3100) and gRPC (3101) ports
EXPOSE 3100 3101

# Create a non-root user for security
RUN addgroup -g 1001 -S quarkus && \
    adduser -u 1001 -S quarkus -G quarkus && \
    chown -R 1001:1001 /deployments

# Switch to the non-root user
USER 1001

ENV JAVA_OPTS_APPEND="-Dquarkus.http.host=0.0.0.0 -Djava.util.logging.manager=org.jboss.logmanager.LogManager"

# Set the entrypoint
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS $JAVA_OPTS_APPEND -jar /deployments/quarkus-run.jar"]

# Default command
CMD []