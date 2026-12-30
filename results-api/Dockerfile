# From the repo root: docker build -t ug31-dashboard ./results-api
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src/main ./src/main
COPY src/test ./src/test
RUN mvn -B -ntp verify

FROM eclipse-temurin:17-jre-alpine-3.24
RUN apk upgrade --no-cache
WORKDIR /app
COPY --from=build /build/target/results-api.jar ./results-api.jar
USER 10001:10001
ENV RESULTS_BIND_HOST=0.0.0.0 RESULTS_BACKEND=aws
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "results-api.jar"]
CMD ["serve", "8081"]
