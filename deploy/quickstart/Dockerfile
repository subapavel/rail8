# The quickstart's node image (docs/QUICKSTART.md, docker-compose.yml service `rail8`). It copies what the host built —
#   ./mvnw -B -ntp -q clean package -DskipTests -pl :rail8-node -am
# — the node's jar (its manifest names Main and a lib/ class path) and target/lib. Build context: the repository root;
# Dockerfile.dockerignore keeps the context to those files.
FROM eclipse-temurin:25.0.4.1_1-jre-noble

RUN useradd --system --user-group --uid 10001 --create-home --home-dir /var/lib/rail8 rail8

WORKDIR /opt/rail8
COPY platform/node/target/lib/ lib/
COPY platform/node/target/rail8-node-*.jar ./
# exactly one node jar, under a name that does not carry the version
RUN set -- rail8-node-*.jar && [ "$#" -eq 1 ] && [ -f "$1" ] && mv "$1" rail8-node.jar
# the compose stacks' health check: GET /health over plain HTTP, or over HTTPS when RAIL8_ADMIN_TLS_CERT is set
COPY --chmod=755 deploy/quickstart/health.sh ./

USER rail8
ENV RAIL8_DATA_DIR=/var/lib/rail8
# 8080: the demo's http-in; 8081: the admin API and /health
EXPOSE 8080 8081
ENTRYPOINT ["java", "-jar", "/opt/rail8/rail8-node.jar"]
