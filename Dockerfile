# syntax=docker/dockerfile:1
# Both services are built once; MODULE only picks which jar goes into the final image.
FROM eclipse-temurin:25-jdk-noble AS build
WORKDIR /src
RUN apt-get update -qq && apt-get install -y -qq unzip >/dev/null && rm -rf /var/lib/apt/lists/*
COPY . .
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    ./mvnw -q -B -Dmaven.test.skip=true package \
    && for m in payments fakebank; do cp $m/target/$m-*-exec.jar /$m.jar; done

FROM eclipse-temurin:25-jre-noble
ARG MODULE
RUN useradd --system --uid 10001 app
USER app
COPY --from=build /${MODULE}.jar /app.jar
ENV JAVA_TOOL_OPTIONS="-Xmx200m -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "/app.jar"]
