# Image for a command-line tool (no Spring at runtime, so no layer extraction: one executable jar).
#   docker build -f infra/docker/tool.Dockerfile --build-arg MODULE=tools/invariant-checker -t tourledger/invariant-checker .
FROM eclipse-temurin:21-jre-alpine
ARG MODULE
# Fixed numeric ids: Kubernetes' runAsNonRoot can only verify a numeric USER (deploy/helm sets the same ids).
RUN addgroup -S -g 10001 app && adduser -S -u 10001 -G app app
WORKDIR /app
COPY ${MODULE}/target/*.jar app.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
