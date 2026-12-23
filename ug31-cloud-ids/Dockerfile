# Detection worker image (Member 2).
# Build from this folder:   docker build -t ug31-worker .
#
# Two stages: the first builds the jar with Maven, the second keeps only Java and the built files,
# so the final image is smaller and has no build tools in it.

# ---- Stage 1: build ----
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
# Copy the pom first: Docker reuses the downloaded libraries if only the code changed (faster rebuilds).
COPY pom.xml .
RUN mvn -B -q dependency:go-offline || true
COPY src ./src
# Tests run in GitHub Actions, so skip them here.
RUN mvn -B -q -DskipTests package

# ---- Stage 2: run ----
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/target/cloud-ids.jar /app/app.jar
COPY --from=build /src/target/lib /app/lib
# A copy of the model inside the image, used when MODEL_BUCKET is not set (e.g. running locally).
COPY models/ids-model.bin /app/models/ids-model.bin
# Run as a normal user, not root.
RUN useradd --system --uid 10001 worker
USER worker
# Let Java use up to 75% of the container's memory.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["java", "-cp", "/app/app.jar:/app/lib/*", "ids.cloud.Worker"]
