#!/bin/bash

# Deploy or tear down Strimzi operator and Kafka cluster for local development

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
STRIMZI_DIR="$SCRIPT_DIR/../manifests/strimzi"

OPERATOR_NS="strimzi"
KAFKA_NS="strimzi-kafka"
CLUSTER_NAME="mcp-cluster"
MIRROR_NS="strimzi-kafka-mirror"
MIRROR_MAKER_NS="strimzi-mirror-maker"
MIRROR_CLUSTER="mcp-cluster-mirror"

INSTALL_PROMETHEUS=false
INSTALL_LOKI=false
INSTALL_ELASTICSEARCH=false
INSTALL_DRAIN_CLEANER=false
INSTALL_CONNECT=false
INSTALL_BRIDGE=false
INSTALL_MIRROR_MAKER=false
INSTALL_TEST_CLIENTS=false
INSTALL_JAEGER=false
OCP=false

# Colors
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

log_info()    { echo -e "${BLUE}[INFO]  $1${NC}"; }
log_success() { echo -e "${GREEN}[OK]    $1${NC}"; }
log_warning() { echo -e "${YELLOW}[WARN]  $1${NC}"; }
log_error()   { echo -e "${RED}[ERROR] $1${NC}"; }

copy_secret() {
    local secret_name="$1"
    local source_ns="$2"
    local target_ns="$3"
    log_info "Copying secret '$secret_name' from $source_ns to $target_ns..."
    kubectl get secret "$secret_name" -n "$source_ns" -o json \
        | jq 'del(.metadata.resourceVersion, .metadata.uid, .metadata.creationTimestamp,
              .metadata.managedFields, .metadata.ownerReferences, .metadata.namespace)' \
        | kubectl apply -n "$target_ns" -f -
}

check_kubectl() {
    if ! command -v kubectl &> /dev/null; then
        log_error "kubectl is not installed."
        exit 1
    fi
    if ! kubectl cluster-info &> /dev/null; then
        log_error "Cannot connect to Kubernetes cluster. Check your kubeconfig."
        exit 1
    fi
    log_success "kubectl connected to cluster"
}

enable_user_workload_monitoring() {
    log_info "Enabling OpenShift user-workload monitoring..."
    kubectl apply -f - <<'UWMEOF'
apiVersion: v1
kind: ConfigMap
metadata:
  name: cluster-monitoring-config
  namespace: openshift-monitoring
data:
  config.yaml: |
    enableUserWorkload: true
UWMEOF
    log_info "Waiting for user-workload monitoring pods..."
    kubectl wait --for=condition=Available \
        deployment/prometheus-operator \
        -n openshift-user-workload-monitoring \
        --timeout=300s 2>/dev/null || true
    log_success "User-workload monitoring enabled"
}

deploy_prometheus() {
    "$SCRIPT_DIR/setup-prometheus.sh" deploy
}

teardown_prometheus() {
    "$SCRIPT_DIR/setup-prometheus.sh" teardown
}

deploy_loki() {
    if [ "$OCP" = true ]; then
        "$SCRIPT_DIR/setup-loki.sh" deploy
    else
        "$SCRIPT_DIR/setup-loki-kind.sh" deploy
    fi
}

teardown_loki() {
    if [ "$OCP" = true ]; then
        "$SCRIPT_DIR/setup-loki.sh" teardown
    else
        "$SCRIPT_DIR/setup-loki-kind.sh" teardown
    fi
}

deploy_elasticsearch() {
    if [ "$OCP" = true ]; then
        "$SCRIPT_DIR/setup-elasticsearch.sh" deploy
    else
        "$SCRIPT_DIR/setup-elasticsearch-kind.sh" deploy
    fi
}

teardown_elasticsearch() {
    if [ "$OCP" = true ]; then
        "$SCRIPT_DIR/setup-elasticsearch.sh" teardown
    else
        "$SCRIPT_DIR/setup-elasticsearch-kind.sh" teardown
    fi
}

deploy_jaeger() {
    "$SCRIPT_DIR/setup-jaeger.sh" deploy
}

teardown_jaeger() {
    "$SCRIPT_DIR/setup-jaeger.sh" teardown
}

deploy_cert_manager() {
    if [ "$OCP" = true ]; then
        "$SCRIPT_DIR/setup-cert-manager.sh" deploy --ocp
    else
        "$SCRIPT_DIR/setup-cert-manager.sh" deploy
    fi
}

teardown_cert_manager() {
    if [ "$OCP" = true ]; then
        "$SCRIPT_DIR/setup-cert-manager.sh" teardown --ocp
    else
        "$SCRIPT_DIR/setup-cert-manager.sh" teardown
    fi
}

deploy_drain_cleaner() {
    local drain_cleaner_dir="$STRIMZI_DIR/drain-cleaner"
    local drain_cleaner_ns="strimzi-drain-cleaner"

    deploy_cert_manager

    if [ "$OCP" = true ]; then
        log_info "Deploying Strimzi Drain Cleaner (OpenShift)..."
        kubectl apply -k "$drain_cleaner_dir/openshift/"
    else
        log_info "Deploying Strimzi Drain Cleaner (cert-manager)..."
        kubectl apply -k "$drain_cleaner_dir/certmanager/"
    fi

    log_info "Waiting for Drain Cleaner to be ready..."
    kubectl wait --for=condition=Available \
        deployment/strimzi-drain-cleaner \
        -n "$drain_cleaner_ns" \
        --timeout=120s
    log_success "Strimzi Drain Cleaner is ready"
}

teardown_drain_cleaner() {
    local drain_cleaner_dir="$STRIMZI_DIR/drain-cleaner"
    local drain_cleaner_ns="strimzi-drain-cleaner"

    log_info "Removing Strimzi Drain Cleaner..."
    if [ "$OCP" = true ]; then
        kubectl delete -k "$drain_cleaner_dir/openshift/" --ignore-not-found
    else
        kubectl delete -k "$drain_cleaner_dir/certmanager/" --ignore-not-found
    fi

    log_info "Deleting namespace $drain_cleaner_ns..."
    kubectl delete namespace "$drain_cleaner_ns" --ignore-not-found --timeout=60s 2>/dev/null || true
    log_success "Drain Cleaner removed"
}

CONNECT_READY=true

deploy_connect() {
    log_info "Deploying KafkaConnect..."
    if [ "$OCP" = true ]; then
        kubectl apply -k "$STRIMZI_DIR/kafka-connect-openshift/"
    else
        kubectl apply -k "$STRIMZI_DIR/kafka-connect/"
    fi

    # Connect is optional for the rest of the stack: report a failure but keep deploying
    # Bridge, MirrorMaker2 and the test clients.
    log_info "Waiting for KafkaConnect user to be ready..."
    if ! kubectl wait kafkauser/mcp-connect-user \
            --for=condition=Ready \
            -n "$KAFKA_NS" \
            --timeout=120s; then
        log_warning "KafkaConnect user did not become ready; continuing without waiting for KafkaConnect"
        CONNECT_READY=false
        return 0
    fi

    log_info "Waiting for KafkaConnect to be ready..."
    if kubectl wait kafkaconnect/mcp-connect \
            --for=condition=Ready \
            -n "$KAFKA_NS" \
            --timeout=300s; then
        log_success "KafkaConnect is ready"
    else
        CONNECT_READY=false
        log_warning "KafkaConnect did not become ready; continuing. Inspect with: kubectl describe kafkaconnect/mcp-connect -n $KAFKA_NS"
    fi
}

teardown_connect() {
    log_info "Removing KafkaConnect..."
    if [ "$OCP" = true ]; then
        kubectl delete -k "$STRIMZI_DIR/kafka-connect-openshift/" --ignore-not-found
    else
        kubectl delete -k "$STRIMZI_DIR/kafka-connect/" --ignore-not-found
    fi
    log_success "KafkaConnect removed"
}

deploy_bridge() {
    log_info "Deploying KafkaBridge..."
    kubectl apply -k "$STRIMZI_DIR/kafka-bridge/"

    log_info "Waiting for KafkaBridge user to be ready..."
    kubectl wait kafkauser/mcp-bridge-user \
        --for=condition=Ready \
        -n "$KAFKA_NS" \
        --timeout=120s

    log_info "Waiting for KafkaBridge to be ready..."
    kubectl wait kafkabridge/mcp-bridge \
        --for=condition=Ready \
        -n "$KAFKA_NS" \
        --timeout=300s
    log_success "KafkaBridge is ready"
}

teardown_bridge() {
    log_info "Removing KafkaBridge..."
    kubectl delete -k "$STRIMZI_DIR/kafka-bridge/" --ignore-not-found
    log_success "KafkaBridge removed"
}

deploy_mirror_maker() {
    log_info "Deploying mirror cluster, MirrorMaker2, and verification consumer..."
    kubectl apply -k "$STRIMZI_DIR/kafka-mirror-maker/"

    log_info "Waiting for MirrorMaker2 user to be ready..."
    kubectl wait kafkauser/mm2-user \
        --for=condition=Ready \
        -n "$KAFKA_NS" \
        --timeout=120s

    copy_secret "mcp-cluster-cluster-ca-cert" "$KAFKA_NS" "$MIRROR_MAKER_NS"
    copy_secret "mm2-user" "$KAFKA_NS" "$MIRROR_MAKER_NS"

    log_info "Waiting for mirror cluster to be ready (this may take a few minutes)..."
    kubectl wait kafka/"$MIRROR_CLUSTER" \
        --for=condition=Ready \
        -n "$MIRROR_NS" \
        --timeout=600s
    log_success "Mirror Kafka cluster is ready"

    log_info "Waiting for MirrorMaker2 to be ready..."
    kubectl wait kafkamirrormaker2/mcp-mirror-maker \
        --for=condition=Ready \
        -n "$MIRROR_MAKER_NS" \
        --timeout=300s
    log_success "MirrorMaker2 is ready"

    log_info "Mirror consumer deployed — check logs with: kubectl logs -n $MIRROR_NS deployment/mirror-consumer"
}

teardown_mirror_maker() {
    log_info "Removing MirrorMaker2, mirror cluster, and verification consumer..."
    kubectl delete -k "$STRIMZI_DIR/kafka-mirror-maker/" --ignore-not-found
    kubectl delete namespace "$MIRROR_NS" --ignore-not-found --timeout=60s 2>/dev/null || true
    kubectl delete namespace "$MIRROR_MAKER_NS" --ignore-not-found --timeout=60s 2>/dev/null || true
    log_success "MirrorMaker2 and mirror cluster removed"
}

deploy_test_clients() {
    log_info "Deploying test clients..."
    kubectl apply -k "$STRIMZI_DIR/test-clients/"

    log_info "Waiting for test client user to be ready..."
    kubectl wait kafkauser/mcp-test-client \
        --for=condition=Ready \
        -n "$KAFKA_NS" \
        --timeout=120s

    log_info "Waiting for test topic to be ready..."
    kubectl wait kafkatopic/mcp-test-topic \
        --for=condition=Ready \
        -n "$KAFKA_NS" \
        --timeout=120s
    log_success "Test clients deployed"
}

teardown_test_clients() {
    log_info "Removing test clients..."
    kubectl delete -k "$STRIMZI_DIR/test-clients/" --ignore-not-found
    log_success "Test clients removed"
}

deploy() {
    check_kubectl

    if [ "$OCP" = true ]; then
        enable_user_workload_monitoring
    fi

    if [ "$INSTALL_PROMETHEUS" = true ]; then
        deploy_prometheus
    fi

    if [ "$INSTALL_LOKI" = true ]; then
        deploy_loki
    fi

    if [ "$INSTALL_ELASTICSEARCH" = true ]; then
        deploy_elasticsearch
    fi

    if [ "$INSTALL_JAEGER" = true ]; then
        deploy_jaeger
    fi

    if [ "$INSTALL_DRAIN_CLEANER" = true ]; then
        deploy_drain_cleaner
    fi

    log_info "Deploying Strimzi operator..."
    kubectl apply -k "$STRIMZI_DIR/strimzi-operator/"

    log_info "Waiting for Strimzi operator to be ready..."
    kubectl wait --for=condition=Available \
        deployment/strimzi-cluster-operator \
        -n "$OPERATOR_NS" \
        --timeout=120s
    log_success "Strimzi operator is ready"

    log_info "Deploying Kafka cluster '$CLUSTER_NAME'..."
    if [ "$OCP" = true ]; then
        log_info "Using OpenShift route listener"
        kubectl apply -k "$STRIMZI_DIR/kafka/"
    else
        log_info "Using NodePort listener"
        kubectl apply -k "$STRIMZI_DIR/kafka-kubernetes/"
    fi

    log_info "Waiting for Kafka cluster to be ready (this may take a few minutes)..."
    kubectl wait kafka/"$CLUSTER_NAME" \
        --for=condition=Ready \
        -n "$KAFKA_NS" \
        --timeout=600s
    log_success "Kafka cluster '$CLUSTER_NAME' is ready"

    log_info "Waiting for KafkaUsers to be ready..."
    kubectl wait kafkauser -l strimzi.io/cluster="$CLUSTER_NAME" \
        --for=condition=Ready \
        -n "$KAFKA_NS" \
        --timeout=120s
    log_success "KafkaUsers are ready"

    if [ "$INSTALL_CONNECT" = true ]; then
        deploy_connect
    fi

    if [ "$INSTALL_BRIDGE" = true ]; then
        deploy_bridge
    fi

    if [ "$INSTALL_MIRROR_MAKER" = true ]; then
        deploy_mirror_maker
    fi

    if [ "$INSTALL_TEST_CLIENTS" = true ]; then
        deploy_test_clients
    fi

    echo ""
    log_success "Deployment complete"
    echo ""
    if [ "$INSTALL_PROMETHEUS" = true ]; then
        echo "Monitoring namespace: monitoring"
    fi
    if [ "$INSTALL_LOKI" = true ]; then
        if [ "$OCP" = true ]; then
            echo "Logging namespace:   openshift-logging"
        else
            echo "Logging namespace:   logging"
        fi
    fi
    if [ "$INSTALL_ELASTICSEARCH" = true ]; then
        if [ "$OCP" = true ]; then
            echo "Logging namespace:   elasticsearch-logging"
        else
            echo "Logging namespace:   elasticsearch"
        fi
    fi
    if [ "$INSTALL_JAEGER" = true ]; then
        echo "Jaeger namespace:    observability"
    fi
    if [ "$INSTALL_DRAIN_CLEANER" = true ]; then
        echo "Drain Cleaner ns:    strimzi-drain-cleaner"
    fi
    echo "Operator namespace:  $OPERATOR_NS"
    echo "Kafka namespace:     $KAFKA_NS"
    echo "Cluster name:        $CLUSTER_NAME"
    if [ "$INSTALL_CONNECT" = true ]; then
        if [ "$CONNECT_READY" = true ]; then
            echo "KafkaConnect:        mcp-connect"
        else
            echo "KafkaConnect:        mcp-connect (NOT READY, see warning above)"
        fi
    fi
    if [ "$INSTALL_BRIDGE" = true ]; then
        echo "KafkaBridge:         mcp-bridge"
    fi
    if [ "$INSTALL_MIRROR_MAKER" = true ]; then
        echo "Mirror cluster:      $MIRROR_CLUSTER (ns: $MIRROR_NS)"
        echo "MirrorMaker2:        mcp-mirror-maker (ns: $MIRROR_MAKER_NS)"
        echo "Mirror consumer:     mirror-consumer (ns: $MIRROR_NS)"
    fi
    if [ "$INSTALL_TEST_CLIENTS" = true ]; then
        echo "Test clients:        kafka-producer, kafka-consumer, http-producer, http-consumer"
    fi
    echo ""
    echo "Verify with:"
    if [ "$INSTALL_PROMETHEUS" = true ]; then
        echo "  kubectl get pods -n monitoring"
    fi
    if [ "$INSTALL_LOKI" = true ]; then
        if [ "$OCP" = true ]; then
            echo "  kubectl get pods -n openshift-logging"
        else
            echo "  kubectl get pods -n logging"
        fi
    fi
    if [ "$INSTALL_ELASTICSEARCH" = true ]; then
        echo "  kubectl get pods -n elasticsearch"
    fi
    if [ "$INSTALL_JAEGER" = true ]; then
        echo "  kubectl get pods -n observability"
    fi
    if [ "$INSTALL_DRAIN_CLEANER" = true ]; then
        echo "  kubectl get pods -n strimzi-drain-cleaner"
    fi
    echo "  kubectl get pods -n $OPERATOR_NS"
    echo "  kubectl get pods -n $KAFKA_NS"
    echo "  kubectl get kafka -n $KAFKA_NS"
    echo "  kubectl get kafkauser -n $KAFKA_NS"
    if [ "$INSTALL_CONNECT" = true ]; then
        echo "  kubectl get kafkaconnect -n $KAFKA_NS"
        echo "  kubectl get kafkaconnector -n $KAFKA_NS"
    fi
    if [ "$INSTALL_BRIDGE" = true ]; then
        echo "  kubectl get kafkabridge -n $KAFKA_NS"
    fi
    if [ "$INSTALL_MIRROR_MAKER" = true ]; then
        echo "  kubectl get kafka -n $MIRROR_NS"
        echo "  kubectl get kafkamirrormaker2 -n $MIRROR_MAKER_NS"
        echo "  kubectl logs -n $MIRROR_NS deployment/mirror-consumer"
    fi
}

delete_kafka_topics() {
    local topics
    topics=$(kubectl get kafkatopic -n "$KAFKA_NS" -o name 2>/dev/null) || true

    if [ -z "$topics" ]; then
        log_info "No KafkaTopics found in namespace $KAFKA_NS"
        return
    fi

    log_info "Deleting all KafkaTopics in namespace $KAFKA_NS..."
    if kubectl delete kafkatopic --all -n "$KAFKA_NS" --timeout=60s 2>/dev/null; then
        log_success "All KafkaTopics deleted"
        return
    fi

    log_warning "Some KafkaTopics are stuck, removing finalizers..."
    for topic in $(kubectl get kafkatopic -n "$KAFKA_NS" -o name 2>/dev/null); do
        kubectl patch "$topic" -n "$KAFKA_NS" -p '{"metadata":{"finalizers":[]}}' --type=merge 2>/dev/null
    done

    kubectl delete kafkatopic --all -n "$KAFKA_NS" --ignore-not-found --timeout=30s 2>/dev/null
    log_success "KafkaTopics cleaned up"
}

teardown() {
    check_kubectl

    if [ "$INSTALL_TEST_CLIENTS" = true ]; then
        teardown_test_clients
    fi

    if [ "$INSTALL_MIRROR_MAKER" = true ]; then
        teardown_mirror_maker
    fi

    if [ "$INSTALL_CONNECT" = true ]; then
        teardown_connect
    fi

    if [ "$INSTALL_BRIDGE" = true ]; then
        teardown_bridge
    fi

    delete_kafka_topics

    log_info "Removing Kafka cluster..."
    if [ "$OCP" = true ]; then
        kubectl delete -k "$STRIMZI_DIR/kafka/" --ignore-not-found
    else
        kubectl delete -k "$STRIMZI_DIR/kafka-kubernetes/" --ignore-not-found
    fi

    if [ "$INSTALL_DRAIN_CLEANER" = true ]; then
        teardown_drain_cleaner
    fi

    log_info "Removing Strimzi operator..."
    kubectl delete -k "$STRIMZI_DIR/strimzi-operator/" --ignore-not-found

    if [ "$INSTALL_PROMETHEUS" = true ]; then
        teardown_prometheus
    fi

    if [ "$INSTALL_LOKI" = true ]; then
        teardown_loki
    fi

    if [ "$INSTALL_ELASTICSEARCH" = true ]; then
        teardown_elasticsearch
    fi

    if [ "$INSTALL_JAEGER" = true ]; then
        teardown_jaeger
    fi

    log_success "Teardown complete"
}

COMMAND="deploy"

for arg in "$@"; do
    case "$arg" in
        "deploy"|"up"|"teardown"|"down"|"delete"|"help"|"-h"|"--help")
            COMMAND="$arg"
            ;;
        "--prometheus")
            INSTALL_PROMETHEUS=true
            ;;
        "--loki")
            INSTALL_LOKI=true
            ;;
        "--elasticsearch")
            INSTALL_ELASTICSEARCH=true
            ;;
        "--drain-cleaner")
            INSTALL_DRAIN_CLEANER=true
            ;;
        "--connect")
            INSTALL_CONNECT=true
            ;;
        "--bridge")
            INSTALL_BRIDGE=true
            ;;
        "--mirror-maker")
            INSTALL_MIRROR_MAKER=true
            ;;
        "--test-clients")
            INSTALL_TEST_CLIENTS=true
            ;;
        "--jaeger")
            INSTALL_JAEGER=true
            ;;
        "--ocp")
            OCP=true
            ;;
        *)
            log_error "Unknown option: $arg"
            exit 1
            ;;
    esac
done

case "$COMMAND" in
    "deploy"|"up")
        deploy
        ;;
    "teardown"|"down"|"delete")
        teardown
        ;;
    "help"|"-h"|"--help")
        echo "Usage: $0 [command] [options]"
        echo ""
        echo "Commands:"
        echo "  deploy   - Deploy Strimzi operator and Kafka cluster (default)"
        echo "  teardown - Remove Strimzi operator and Kafka cluster"
        echo "  help     - Show this help"
        echo ""
        echo "Options:"
        echo "  --ocp            Use OpenShift route listener (default: NodePort)"
        echo "  --prometheus     Also deploy/remove Prometheus for metrics collection"
        echo "  --loki           Also deploy/remove Loki for log collection (OpenShift: LokiStack, otherwise standalone Loki + Alloy)"
        echo "  --elasticsearch  Also deploy/remove Elasticsearch for log collection (Kind clusters)"
        echo "  --drain-cleaner  Also deploy/remove Strimzi Drain Cleaner"
        echo "  --connect        Also deploy/remove KafkaConnect with a sample connector"
        echo "  --bridge         Also deploy/remove KafkaBridge (HTTP REST API to Kafka)"
        echo "  --mirror-maker   Also deploy/remove mirror Kafka cluster + MirrorMaker2 (separate namespaces)"
        echo "  --jaeger         Also deploy/remove Jaeger for tracing"
        echo "  --test-clients   Also deploy/remove test clients (Kafka + HTTP producers/consumers)"
        ;;
    *)
        log_error "Unknown command: $COMMAND"
        echo "Use '$0 help' for usage information"
        exit 1
        ;;
esac
