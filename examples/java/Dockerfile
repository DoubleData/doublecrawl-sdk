# Build context: the repository root.
#   docker build -f examples/java/Dockerfile -t doublecrawl-verify-java .
#   docker run --rm -e DOUBLECRAWL_API_KEY -e DOUBLECRAWL_BILLING_KEY doublecrawl-verify-java
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY java ./java
COPY examples/java ./examples/java
RUN ./java/gradlew --no-daemon --quiet -p examples/java installDist

FROM eclipse-temurin:25-jre
COPY --from=build /src/examples/java/build/install/doublecrawl-check /app
USER nobody
ENTRYPOINT ["/app/bin/doublecrawl-check"]
