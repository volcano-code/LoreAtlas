FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /build/apps/api
COPY apps/api/pom.xml ./pom.xml
RUN mvn -B dependency:go-offline
COPY apps/api/src ./src
COPY data/reading-routes.v1.json /build/data/reading-routes.v1.json
RUN mvn -B verify
RUN set -eu; set -- target/catalogue-api-*.jar; test "$#" -eq 1; test -f "$1"; cp "$1" /build/app.jar
COPY ops/health/HttpHealthProbe.java /build/health/HttpHealthProbe.java
RUN javac --release 21 -d /build/health /build/health/HttpHealthProbe.java

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN groupadd --system loreatlas && useradd --system --gid loreatlas --home /app loreatlas
COPY --from=build /build/app.jar /app/app.jar
COPY --from=build /build/health/HttpHealthProbe.class /app/health/HttpHealthProbe.class
COPY data/catalogue.v1.json /app/data/catalogue.v1.json
ENV LOREATLAS_SEED_PATH=/app/data/catalogue.v1.json
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70.0 -Dfile.encoding=UTF-8"
USER loreatlas
EXPOSE 18080
HEALTHCHECK --interval=15s --timeout=4s --start-period=45s --retries=3 CMD ["java", "-cp", "/app/health", "HttpHealthProbe", "http://127.0.0.1:18080/api/v1/health/ready"]
ENTRYPOINT ["java","-jar","/app/app.jar"]
