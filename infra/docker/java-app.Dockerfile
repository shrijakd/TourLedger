# One image recipe for every Spring Boot service (tools without Spring use tool.Dockerfile).
#
#   ./mvnw -DskipTests package
#   docker build -f infra/docker/java-app.Dockerfile --build-arg MODULE=services/booking-service -t tourledger/booking-service .
#
# compose.yaml (profile "apps") builds all of them this way. The jar is built by Maven, not inside the image: one
# build, one dependency cache, and the CI pipeline (Phase 8) publishes the same artifact it tested.

FROM eclipse-temurin:21-jre-alpine AS layers
ARG MODULE
WORKDIR /build
COPY ${MODULE}/target/*.jar app.jar
# Split the fat jar into layers. Dependencies change rarely and the application often, so a rebuild after a code
# change only replaces the small top layer (and a pull downloads only that).
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM eclipse-temurin:21-jre-alpine
# Fixed numeric ids: Kubernetes' runAsNonRoot can only verify a numeric USER (deploy/helm sets the same ids).
RUN addgroup -S -g 10001 app && adduser -S -u 10001 -G app app
WORKDIR /app
COPY --from=layers /build/extracted/dependencies/ ./
COPY --from=layers /build/extracted/spring-boot-loader/ ./
COPY --from=layers /build/extracted/snapshot-dependencies/ ./
COPY --from=layers /build/extracted/application/ ./
USER 10001:10001
# The heap follows the container's memory limit instead of the host's RAM. Exit on OOM: a JVM that keeps running
# after an OutOfMemoryError is in an unknown state; the orchestrator restarts a clean one.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
