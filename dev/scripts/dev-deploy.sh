#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$SCRIPT_DIR/../.."

MODULE="strimzi-mcp"
BASE_IMAGE="quay.io/streamshub/$MODULE:latest"
OCP=false
LOKI=false
ELASTICSEARCH=false
PROMETHEUS=false
OTEL=false
SENSITIVE=false
LOADER=""

# Namespaces that receive the optional sensitive Role (Secrets + pods/proxy) with --sensitive.
# Defaults match the namespaces created by setup-strimzi.sh; missing namespaces are skipped.
SENSITIVE_NAMESPACES="${SENSITIVE_NAMESPACES:-strimzi-kafka strimzi-kafka-mirror strimzi-drain-cleaner}"

usage() {
    echo "Usage: $0 <image> [--kind | --minikube | --k3d] [--ocp]"
    echo ""
    echo "Deploy the MCP server to the current Kubernetes context using the dev overlay."
    echo ""
    echo "Arguments:"
    echo "  <image>      Container image to deploy (e.g. quay.io/streamshub/strimzi-mcp:0.1.0-SNAPSHOT)"
    echo ""
    echo "Options:"
    echo "  --kind       Load image into Kind cluster before deploying (works with Docker and Podman;"
    echo "               cluster name from \$KIND_CLUSTER_NAME, else the kubectl context kind-<name>)"
    echo "  --minikube   Load image into Minikube before deploying"
    echo "  --k3d        Import image into k3d cluster before deploying"
    echo "  --ocp          Deploy with OpenShift Route for external access (required on OpenShift for"
    echo "                 --loki and --prometheus; without it they use standalone Loki / Prometheus)"
    echo "  --loki         Enable Loki log provider"
    echo "                 (OCP: OCP Logging with sa-token auth | Kind: no auth)"
    echo "  --elasticsearch Enable Elasticsearch log provider"
    echo "                 (OCP: ECK with API key from elasticsearch-mcp-read-token | Kind: no auth)"
    echo "  --prometheus   Enable Prometheus metrics provider"
    echo "                 (OCP: Thanos Querier with sa-token auth | Kind: in-cluster Prometheus, no auth)"
    echo "  --otel         Enable OpenTelemetry tracing"
    echo "                 (defaults to Jaeger in observability namespace)"
    echo "  --sensitive    Grant the optional sensitive Role (Secrets, pods/proxy) in the Strimzi"
    echo "                 namespaces: enables certificate checks and Drain Cleaner TLS checks"
    echo "                 (namespaces: \$SENSITIVE_NAMESPACES, default:"
    echo "                  strimzi-kafka strimzi-kafka-mirror strimzi-drain-cleaner)"
    echo ""
    echo "Examples:"
    echo "  $0 quay.io/streamshub/strimzi-mcp:latest"
    echo "  $0 quay.io/streamshub/strimzi-mcp:test --kind"
    echo "  $0 my-registry.io/strimzi-mcp:dev --minikube"
    echo "  $0 quay.io/streamshub/strimzi-mcp:latest --ocp"
    echo "  $0 quay.io/streamshub/strimzi-mcp:latest --ocp --loki --prometheus"
    echo "  $0 quay.io/streamshub/strimzi-mcp:latest --kind --elasticsearch"
    echo "  $0 quay.io/streamshub/strimzi-mcp:latest --ocp --loki --prometheus --sensitive"
    echo ""
    echo "Override defaults with environment variables:"
    echo "  SENSITIVE_NAMESPACES=\"my-kafka my-other-kafka\" \\"
    echo "    $0 <image> --sensitive"
    echo ""
    echo "  QUARKUS_REST_CLIENT_LOKI_URL=https://custom:3100 \\"
    echo "    $0 <image> --ocp --loki"
    echo ""
    echo "  QUARKUS_REST_CLIENT_OPENSEARCH_URL=http://elasticsearch:9200 \\"
    echo "    MCP_LOG_OPENSEARCH_INDEX_PATTERN=app-logs-* \\"
    echo "    $0 <image> --kind --elasticsearch"
    echo ""
    echo "  QUARKUS_REST_CLIENT_PROMETHEUS_URL=http://prometheus:9090 \\"
    echo "    $0 <image> --ocp --prometheus"
    echo ""
    echo "When using a local cluster (Kind, Minikube, k3d), the loader flag loads the image"
    echo "directly so no registry push is needed. Without a loader flag, the image must be"
    echo "pushed to a registry accessible by the cluster."
    echo ""
    echo "Prerequisites for --elasticsearch on OpenShift:"
    echo "  Run dev/scripts/setup-elasticsearch.sh first to deploy ECK and create API keys."
    echo ""
    echo "Build the image first with Maven:"
    echo "  ./mvnw package -pl strimzi-mcp -am -DskipTests \\"
    echo "    -Dquarkus.container-image.build=true \\"
    echo "    -Dquarkus.container-image.tag=<tag>"
    echo ""
    echo "To build and push to a custom registry:"
    echo "  ./mvnw package -pl strimzi-mcp -am -DskipTests \\"
    echo "    -Dquarkus.container-image.build=true \\"
    echo "    -Dquarkus.container-image.push=true \\"
    echo "    -Dquarkus.container-image.registry=quay.io \\"
    echo "    -Dquarkus.container-image.group=kornys \\"
    echo "    -Dquarkus.container-image.name=mcp-server \\"
    echo "    -Dquarkus.container-image.tag=latest"
    echo ""
    echo "  Then deploy:"
    echo "  $0 quay.io/kornys/mcp-server:latest"
    exit 1
}

if [ $# -lt 1 ]; then
    usage
fi

IMAGE="$1"
shift

for arg in "$@"; do
    case "$arg" in
        --kind)     LOADER="kind" ;;
        --minikube) LOADER="minikube" ;;
        --k3d)      LOADER="k3d" ;;
        --ocp)      OCP=true ;;
        --loki)     LOKI=true ;;
        --elasticsearch) ELASTICSEARCH=true ;;
        --prometheus) PROMETHEUS=true ;;
        --otel)     OTEL=true ;;
        --sensitive) SENSITIVE=true ;;
        *)
            echo "Unknown option: $arg"
            usage
            ;;
    esac
done

cd "$PROJECT_ROOT"

# Resolve the kind cluster name: KIND_CLUSTER_NAME wins, then the current kubectl
# context ("kind-<name>"), then kind's default name "kind".
resolve_kind_cluster_name() {
    if [ -n "${KIND_CLUSTER_NAME:-}" ]; then
        echo "$KIND_CLUSTER_NAME"
        return
    fi
    local context
    context="$(kubectl config current-context 2>/dev/null || true)"
    case "$context" in
        kind-*) echo "${context#kind-}" ;;
        *)      echo "kind" ;;
    esac
}

# Load an image into kind. `kind load docker-image` needs a working Docker-compatible
# daemon API and fails with Podman 6, so fall back to an image archive, which works with
# both engines.
load_image_into_kind() {
    local image="$1" cluster="$2"
    if [ "${CONTAINER_ENGINE:-}" != "podman" ] && command -v docker > /dev/null 2>&1 \
            && kind load docker-image "$image" --name "$cluster"; then
        return
    fi
    local engine="${CONTAINER_ENGINE:-}"
    if [ -z "$engine" ]; then
        if command -v podman > /dev/null 2>&1; then engine="podman"; else engine="docker"; fi
    fi
    echo "==> Falling back to '$engine save' + 'kind load image-archive'"
    IMAGE_ARCHIVE="$(mktemp "${TMPDIR:-/tmp}/dev-deploy-image.XXXXXX")"
    trap 'rm -f "$IMAGE_ARCHIVE"' EXIT
    "$engine" save "$image" -o "$IMAGE_ARCHIVE"
    kind load image-archive "$IMAGE_ARCHIVE" --name "$cluster"
}

case "$LOADER" in
    kind)
        CLUSTER_NAME="$(resolve_kind_cluster_name)"
        echo "==> Loading image into Kind cluster '$CLUSTER_NAME'"
        load_image_into_kind "$IMAGE" "$CLUSTER_NAME"
        ;;
    minikube)
        echo "==> Loading image into Minikube"
        minikube image load "$IMAGE"
        ;;
    k3d)
        CLUSTER_NAME="${K3D_CLUSTER_NAME:-k3s-default}"
        echo "==> Importing image into k3d cluster '$CLUSTER_NAME'"
        k3d image import "$IMAGE" -c "$CLUSTER_NAME"
        ;;
esac

if [ "$OCP" = true ]; then
    OVERLAY_DIR="$PROJECT_ROOT/install/$MODULE/overlays/dev-openshift"
else
    OVERLAY_DIR="$PROJECT_ROOT/install/$MODULE/overlays/dev"
fi

echo "==> Deploying $MODULE with image: $IMAGE"
MANIFESTS="$(kustomize build "$OVERLAY_DIR" | sed "s|$BASE_IMAGE|$IMAGE|g")"
if [ -n "$LOADER" ]; then
    # The dev overlay pulls Always so that a pushed image is refreshed. An image loaded into a
    # local cluster exists only on the node and cannot be pulled, so use the loaded copy.
    MANIFESTS="${MANIFESTS//imagePullPolicy: Always/imagePullPolicy: IfNotPresent}"
fi
DEPLOY_NS="streamshub-mcp"
DEPLOY_TARGET="deployment/streamshub-mcp-strimzi"
SA_NAME="streamshub-mcp-strimzi"

echo "$MANIFESTS" | kubectl apply -f -
if [ -n "$LOADER" ]; then
    # Re-loading an image under the same tag does not change the Deployment, so restart the pods
    kubectl -n "$DEPLOY_NS" rollout restart "$DEPLOY_TARGET"
fi

OPTIONAL_DIR="$PROJECT_ROOT/install/$MODULE/optional"

if [ "$OCP" = true ] && { [ "$LOKI" = true ] || [ "$PROMETHEUS" = true ]; }; then
    # cluster-monitoring-view exists only on OpenShift
    echo "==> Granting monitoring RBAC to service account $SA_NAME"
    kubectl apply -f "$OPTIONAL_DIR/clusterrolebinding-cluster-monitoring-view.yaml"
fi

if [ "$LOKI" = true ]; then
    if [ "$OCP" = true ]; then
        echo "==> Granting Loki RBAC to service account $SA_NAME"
        kubectl apply -f "$OPTIONAL_DIR/clusterrole-loki-application-view.yaml"
        kubectl apply -f "$OPTIONAL_DIR/clusterrolebinding-loki-application-view.yaml"
        echo "==> Configuring Loki log provider (OpenShift Logging LokiStack, ViaQ labels)"
        kubectl -n "$DEPLOY_NS" set env "$DEPLOY_TARGET" \
            MCP_LOG_PROVIDER="${MCP_LOG_PROVIDER:-streamshub-loki}" \
            MCP_LOG_LOKI_AUTH_MODE="${MCP_LOG_LOKI_AUTH_MODE:-sa-token}" \
            QUARKUS_REST_CLIENT_LOKI_URL="${QUARKUS_REST_CLIENT_LOKI_URL:-https://logging-loki-gateway-http.openshift-logging.svc:8080/api/logs/v1/application}" \
            MCP_LOG_LOKI_LABEL_NAMESPACE="${MCP_LOG_LOKI_LABEL_NAMESPACE:-kubernetes_namespace_name}" \
            MCP_LOG_LOKI_LABEL_POD="${MCP_LOG_LOKI_LABEL_POD:-kubernetes_pod_name}" \
            MCP_LOG_LOKI_LABEL_CONTAINER="${MCP_LOG_LOKI_LABEL_CONTAINER:-kubernetes_container_name}" \
            MCP_LOG_LOKI_UNWRAP_JSON="${MCP_LOG_LOKI_UNWRAP_JSON:-true}" \
            QUARKUS_TLS_TRUST_ALL="${QUARKUS_TLS_TRUST_ALL:-true}"
    else
        echo "==> Configuring Loki log provider (standalone Loki from setup-loki-kind.sh)"
        kubectl -n "$DEPLOY_NS" set env "$DEPLOY_TARGET" \
            MCP_LOG_PROVIDER="${MCP_LOG_PROVIDER:-streamshub-loki}" \
            MCP_LOG_LOKI_AUTH_MODE="${MCP_LOG_LOKI_AUTH_MODE:-none}" \
            QUARKUS_REST_CLIENT_LOKI_URL="${QUARKUS_REST_CLIENT_LOKI_URL:-http://loki.logging.svc.cluster.local:3100}"
    fi
fi

SENSITIVE_GRANTED=""
if [ "$SENSITIVE" = true ]; then
    echo "==> Granting sensitive RBAC (Secrets, pods/proxy) to service account $SA_NAME"
    for ns in $SENSITIVE_NAMESPACES; do
        if ! kubectl get namespace "$ns" > /dev/null 2>&1; then
            echo "    Skipping namespace '$ns' (not found)"
            continue
        fi
        kubectl apply -n "$ns" -f "$OPTIONAL_DIR/role-sensitive.yaml"
        kubectl apply -n "$ns" -f "$OPTIONAL_DIR/rolebinding-sensitive.yaml"
        SENSITIVE_GRANTED="$SENSITIVE_GRANTED $ns"
    done
fi

if [ "$ELASTICSEARCH" = true ]; then
    echo "==> Configuring Elasticsearch log provider"
    if [ "$OCP" = true ]; then
        # OpenShift: ECK with API key authentication
        ES_TOKEN=$(kubectl get secret elasticsearch-mcp-read-token -n elasticsearch-logging -o jsonpath='{.data.token}' 2>/dev/null | base64 -d || echo "")
        if [ -z "$ES_TOKEN" ]; then
            echo "Warning: elasticsearch-mcp-read-token secret not found. Run dev/scripts/setup-elasticsearch.sh first."
            echo "Falling back to basic auth mode (requires QUARKUS_REST_CLIENT_OPENSEARCH_USERNAME and PASSWORD env vars)."
            kubectl -n "$DEPLOY_NS" set env "$DEPLOY_TARGET" \
                MCP_LOG_PROVIDER="${MCP_LOG_PROVIDER:-streamshub-opensearch}" \
                MCP_LOG_OPENSEARCH_AUTH_MODE="${MCP_LOG_OPENSEARCH_AUTH_MODE:-basic}" \
                QUARKUS_REST_CLIENT_OPENSEARCH_URL="${QUARKUS_REST_CLIENT_OPENSEARCH_URL:-https://elasticsearch-es-http.elasticsearch-logging.svc:9200}" \
                MCP_LOG_OPENSEARCH_INDEX_PATTERN="${MCP_LOG_OPENSEARCH_INDEX_PATTERN:-kubernetes}" \
                QUARKUS_TLS_TRUST_ALL="${QUARKUS_TLS_TRUST_ALL:-true}"
        else
            kubectl -n "$DEPLOY_NS" set env "$DEPLOY_TARGET" \
                MCP_LOG_PROVIDER="${MCP_LOG_PROVIDER:-streamshub-opensearch}" \
                MCP_LOG_OPENSEARCH_AUTH_MODE="${MCP_LOG_OPENSEARCH_AUTH_MODE:-bearer-token}" \
                MCP_LOG_OPENSEARCH_BEARER_TOKEN="$ES_TOKEN" \
                QUARKUS_REST_CLIENT_OPENSEARCH_URL="${QUARKUS_REST_CLIENT_OPENSEARCH_URL:-https://elasticsearch-es-http.elasticsearch-logging.svc:9200}" \
                MCP_LOG_OPENSEARCH_INDEX_PATTERN="${MCP_LOG_OPENSEARCH_INDEX_PATTERN:-kubernetes}" \
                QUARKUS_TLS_TRUST_ALL="${QUARKUS_TLS_TRUST_ALL:-true}"
        fi
    else
        # Kind: no auth, Fluent Bit creates date-suffixed indices
        kubectl -n "$DEPLOY_NS" set env "$DEPLOY_TARGET" \
            MCP_LOG_PROVIDER="${MCP_LOG_PROVIDER:-streamshub-opensearch}" \
            MCP_LOG_OPENSEARCH_AUTH_MODE="${MCP_LOG_OPENSEARCH_AUTH_MODE:-none}" \
            QUARKUS_REST_CLIENT_OPENSEARCH_URL="${QUARKUS_REST_CLIENT_OPENSEARCH_URL:-http://elasticsearch.elasticsearch.svc.cluster.local:9200}" \
            MCP_LOG_OPENSEARCH_INDEX_PATTERN="${MCP_LOG_OPENSEARCH_INDEX_PATTERN:-kubernetes-*}"
    fi
fi

if [ "$PROMETHEUS" = true ]; then
    if [ "$OCP" = true ]; then
        echo "==> Configuring Prometheus metrics provider (OpenShift Thanos Querier)"
        kubectl -n "$DEPLOY_NS" set env "$DEPLOY_TARGET" \
            MCP_METRICS_PROVIDER="${MCP_METRICS_PROVIDER:-streamshub-prometheus}" \
            MCP_METRICS_PROMETHEUS_AUTH_MODE="${MCP_METRICS_PROMETHEUS_AUTH_MODE:-sa-token}" \
            QUARKUS_REST_CLIENT_PROMETHEUS_URL="${QUARKUS_REST_CLIENT_PROMETHEUS_URL:-https://thanos-querier.openshift-monitoring.svc:9091}"
    else
        echo "==> Configuring Prometheus metrics provider (standalone Prometheus from setup-prometheus.sh)"
        kubectl -n "$DEPLOY_NS" set env "$DEPLOY_TARGET" \
            MCP_METRICS_PROVIDER="${MCP_METRICS_PROVIDER:-streamshub-prometheus}" \
            MCP_METRICS_PROMETHEUS_AUTH_MODE="${MCP_METRICS_PROMETHEUS_AUTH_MODE:-none}" \
            QUARKUS_REST_CLIENT_PROMETHEUS_URL="${QUARKUS_REST_CLIENT_PROMETHEUS_URL:-http://prometheus-operated.monitoring.svc:9090}"
    fi
fi

if [ "$OTEL" = true ]; then
    echo "==> Configuring OpenTelemetry tracing"
    kubectl -n "$DEPLOY_NS" set env "$DEPLOY_TARGET" \
        QUARKUS_OTEL_SDK_DISABLED="false" \
        QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT="${QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT:-http://jaeger-collector.observability.svc.cluster.local:4317}"
fi

echo ""
echo "Deployed $MODULE to Kubernetes."
if [ "$LOKI" = true ]; then
    echo "  Loki log provider: enabled"
fi
if [ "$ELASTICSEARCH" = true ]; then
    echo "  Elasticsearch log provider: enabled"
fi
if [ "$PROMETHEUS" = true ]; then
    echo "  Prometheus metrics: enabled"
fi
if [ "$OTEL" = true ]; then
    echo "  OpenTelemetry tracing: enabled"
fi
if [ "$SENSITIVE" = true ]; then
    if [ -n "$SENSITIVE_GRANTED" ]; then
        echo "  Sensitive RBAC: granted in${SENSITIVE_GRANTED}"
    else
        echo "  Sensitive RBAC: no namespace found (checked: $SENSITIVE_NAMESPACES)"
    fi
fi
echo "Watch rollout: kubectl -n $DEPLOY_NS rollout status $DEPLOY_TARGET"
