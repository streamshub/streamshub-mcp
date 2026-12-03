# StreamsHub MCP Server - Tool Test Plan

This test plan is designed to be executed by a code agent (Claude Code, GPT, Copilot, etc.)
connected to the StreamsHub MCP server via MCP protocol. The server must be running against
a dev Kubernetes cluster provisioned using the project's `dev/manifests/` and `dev/scripts/setup-strimzi.sh`.

> **Note:** This test plan works on both OpenShift and plain Kubernetes (kind). Checks that differ are tagged
> `[OpenShift]` or `[kind]`; an untagged check applies to both. See [Environments](#environments).
> On plain Kubernetes, omit `--ocp` from the deploy command. The dev Kafka cluster then has a NodePort listener
> named `external` (port 9666, TLS authentication) in place of the OpenShift `route` listener, and the `console`
> listener uses `scram-sha-512` in both environments.

## Dev Deployment Reference

The dev environment is deployed via:

```bash
# Full deployment with all optional components
./dev/scripts/setup-strimzi.sh deploy \
  --drain-cleaner --connect --bridge --mirror-maker --loki --ocp \
  --test-clients --jaeger
```

On plain Kubernetes (kind), omit `--ocp`; `--loki` then deploys standalone Loki and Alloy (`setup-loki-kind.sh`) and
`--prometheus` deploys the Prometheus operator and instance. Deploy the MCP server with the matching flags:

```bash
# OpenShift
./dev/scripts/dev-deploy.sh <image> --ocp --loki --prometheus --sensitive

# kind (Docker or Podman; loads the image, uses the loaded copy and in-cluster Loki and Prometheus without auth)
./dev/scripts/dev-deploy.sh <image> --kind --loki --prometheus --sensitive
```

The dev manifests install Strimzi operator 1.3.1 (`dev/manifests/strimzi/strimzi-operator/`) and Strimzi Drain Cleaner 1.8.0
(`dev/manifests/strimzi/drain-cleaner/`). `get_strimzi_operator` (T6.2) and `get_drain_cleaner` (T9.2) are expected to report
these versions. Update them when the manifests are bumped.

The Kafka version used throughout this plan is the one pinned in
`dev/manifests/strimzi/kafka/010-Kafka.yaml` (currently `4.3.1`, metadata version `4.3-IV0`).
Update the expected versions below when the manifests are bumped.

### Environments

| Aspect | `[OpenShift]` | `[kind]` |
|---|---|---|
| Setup script | `setup-strimzi.sh deploy ... --ocp` | `setup-strimzi.sh deploy ...` (no `--ocp`; applies `dev/manifests/strimzi/kafka-kubernetes/`) |
| MCP server | `dev-deploy.sh <image> --ocp --loki --prometheus --sensitive` | `dev-deploy.sh <image> --kind --loki --prometheus --sensitive` |
| External Kafka listener | `route` (OpenShift Route, address on port 443) | `external` (NodePort, TLS authentication) |
| Connect image | Built in-cluster from `spec.build` (build checks in T10.2 apply) | Prebuilt image in `spec.image`, no `spec.build` (build checks are SKIP) |
| Loki | OpenShift Logging / Loki Operator with `--ocp --loki`; service-account token auth | Standalone Loki and Alloy (`setup-loki-kind.sh`), no authentication |
| Prometheus | Cluster monitoring (Thanos querier) | Prometheus operator and instance from `--prometheus`, no authentication |
| Volume statistics (T15.2b) | Kubelet volume stats available | Depends on the kubelet: some kind nodes expose none (degraded case) |
| Sensitive RBAC | Apply the sensitive Role and RoleBinding (below) | Same (`dev-deploy.sh --sensitive` applies it for the namespaces it knows) |
| Monitoring ClusterRoleBinding | `cluster-monitoring-view` exists | The ClusterRole does not exist, so the optional binding stays dangling |

With Podman, the kind node container's default PID limit (2048) can be exhausted by the full dev stack; raise it
(for example `podman update --pids-limit 8192 <node-container>`) before deploying all optional components.

### Sensitive RBAC prerequisite

Certificate checks (T2.6, T2.7, T9.3, T15.3, T15.12, T15.12b, E2E-3, E2E-6) read Secrets, which needs the
optional sensitive Role. It is not part of any overlay, so grant it in the Strimzi namespaces before running the plan:

```bash
for ns in strimzi-kafka strimzi-kafka-mirror strimzi-drain-cleaner; do
  kubectl apply -n "$ns" -f install/strimzi-mcp/optional/role-sensitive.yaml
  kubectl apply -n "$ns" -f install/strimzi-mcp/optional/rolebinding-sensitive.yaml
done
```

Without it, these checks return `403 Forbidden` entries in `errors` and the Drain Cleaner TLS check is reported as unverified (`unverified_checks`) and does not fail `overall_ready`.

### Namespaces

| Namespace               | Contents                                      |
|-------------------------|-----------------------------------------------|
| `strimzi`               | Strimzi Cluster Operator                      |
| `strimzi-kafka`         | Main Kafka cluster, topics, users, Connect, Bridge, test clients |
| `strimzi-kafka-mirror`  | Mirror Kafka cluster (`mcp-cluster-mirror`)   |
| `strimzi-mirror-maker`  | KafkaMirrorMaker2 (`mcp-mirror-maker`)        |
| `strimzi-drain-cleaner` | Strimzi Drain Cleaner                         |

### Resources Deployed

**Always deployed (core):**

| Kind           | Name                | Namespace       | Details                                           |
|----------------|---------------------|-----------------|---------------------------------------------------|
| Kafka          | `mcp-cluster`       | `strimzi-kafka` | v4.3.1, 4 listeners (plain/tls/console plus `route` on OpenShift or `external` NodePort on kind), Cruise Control, Kafka Exporter |
| KafkaNodePool  | `controller-np`     | `strimzi-kafka` | 3 replicas, role: controller                      |
| KafkaNodePool  | `broker-np1`        | `strimzi-kafka` | 3 replicas, role: broker, 2x50Gi JBOD             |
| KafkaNodePool  | `broker-np2`        | `strimzi-kafka` | 3 replicas, role: broker, 2x50Gi JBOD             |
| KafkaUser      | `mcp-scram-user`    | `strimzi-kafka` | SCRAM-SHA-512, topic prefix `orders-`, quotas      |
| KafkaUser      | `mcp-tls-user`      | `strimzi-kafka` | TLS, read-all topics/groups                        |
| KafkaUser      | `mcp-admin-user`    | `strimzi-kafka` | SCRAM-SHA-512, cluster-wide admin (intentionally overpermissive) |
| Deployment     | `strimzi-cluster-operator` | `strimzi` | Strimzi operator                             |

**Deployed with `--test-clients`:**

| Kind           | Name                | Namespace       | Details                                           |
|----------------|---------------------|-----------------|---------------------------------------------------|
| KafkaTopic     | `mcp-test-topic`    | `strimzi-kafka` | 3 partitions, 3 replicas                           |
| KafkaUser      | `mcp-test-client`   | `strimzi-kafka` | TLS, access to `mcp-test-topic`                    |

**Deployed with `--connect`:**

| Kind           | Name                   | Namespace       | Details                                        |
|----------------|------------------------|-----------------|------------------------------------------------|
| KafkaConnect   | `mcp-connect`          | `strimzi-kafka` | 1 replica, Camel Timer Source plugin (built in-cluster on OpenShift, prebuilt image on plain Kubernetes) |
| KafkaConnector | `mcp-timer-source`     | `strimzi-kafka` | Camel Timer Source, 1 task, emits every 60s     |
| KafkaTopic     | `mcp-connect-timer-topic` | `strimzi-kafka` | 3 partitions, 3 replicas                    |
| KafkaUser      | `mcp-connect-user`     | `strimzi-kafka` | TLS auth for Connect                            |

**Deployed with `--bridge`:**

| Kind           | Name                   | Namespace       | Details                                        |
|----------------|------------------------|-----------------|------------------------------------------------|
| KafkaBridge    | `mcp-bridge`           | `strimzi-kafka` | 1 replica, HTTP port 8080                       |
| KafkaTopic     | `mcp-bridge-topic`     | `strimzi-kafka` | 3 partitions, 3 replicas                        |
| KafkaUser      | `mcp-bridge-user`      | `strimzi-kafka` | TLS auth for Bridge                              |

**Deployed with `--mirror-maker`:**

| Kind              | Name                  | Namespace               | Details                                  |
|-------------------|-----------------------|-------------------------|------------------------------------------|
| Kafka             | `mcp-cluster-mirror`  | `strimzi-kafka-mirror`  | v4.3.1, 1 combined node, plain listener only, RF=1 |
| KafkaNodePool     | `mirror-combined`     | `strimzi-kafka-mirror`  | 1 replica, roles: controller+broker       |
| KafkaMirrorMaker2 | `mcp-mirror-maker`    | `strimzi-mirror-maker`  | 1 replica, source: mcp-cluster, target: mcp-cluster-mirror |
| KafkaUser         | `mm2-user`            | `strimzi-kafka`         | SCRAM-SHA-512, cluster admin for MM2      |
| KafkaTopic        | `source-orders`       | `strimzi-kafka`         | 3 partitions, 3 replicas, 24h retention   |
| KafkaTopic        | `source-events`       | `strimzi-kafka`         | 3 partitions, 3 replicas, 24h retention   |

**Deployed with `--drain-cleaner`:**

| Kind           | Name                     | Namespace               | Details                                 |
|----------------|--------------------------|-------------------------|-----------------------------------------|
| Deployment     | `strimzi-drain-cleaner`  | `strimzi-drain-cleaner` | Webhook-based drain handler              |

**No KafkaRebalance CR** is included in dev manifests (Cruise Control is enabled but no
rebalance proposal is pre-created).

---

## Test Execution Instructions

For each test case:

1. Call the specified MCP tool with the given parameters
2. Verify the response against the **expected result** criteria
3. Record: PASS / FAIL / SKIP (with reason)
4. If FAIL, capture the error message or unexpected response

Client capability notes:

- **Error codes:** some clients (e.g. Claude Code) show only the error message text, not the JSON-RPC
  `code` or `error.data`. When a test expects a specific code or `error.data` field and only the text is
  visible, record PARTIAL with the text you saw.
- **Sampling:** `analysis` fields, GO/NO-GO verdicts and "highlighted" differences are produced by LLM
  Sampling. With a client that does not advertise Sampling, diagnostics gather all areas and return raw
  data only; judge those tests on the raw data.

Tests are organized into phases. Phases 1-8 test core resources (always available).
Phases 9-13 require optional components (marked with `[requires: --flag]`).
Phase 14+ are cross-cutting.

---

## Phase 1: Fleet Overview and Discovery

### T1.0 - Server instructions and diagnostic descriptions

Both environments. Read the `initialize` result (MCP Inspector shows it, or raw JSON-RPC `initialize`) and `tools/list`.

**Expected:**
- [ ] `instructions` name `get_kafka_cluster`, `get_strimzi_kafka_cluster_overview`, `get_kafka_fleet_overview`, `diagnose_*` with examples, the `diagnose-cluster-issue` prompt and `get_kafka_cluster_logs`
- [ ] No `diagnose_*`, `assess_upgrade_readiness`, `audit_kafka_security` or `compare_kafka_clusters` description mentions Sampling or Elicitation
- [ ] Manual, LLM client: "Tell me about Kafka cluster mcp-cluster" leads to `get_kafka_cluster` or `get_strimzi_kafka_cluster_overview` as the first tool call; note which (client-dependent, not a pass/fail check)

### T1.1 - Fleet Overview (all namespaces)

```
Tool: get_kafka_fleet_overview
Parameters: {}
```

**Expected:**
- [ ] Response lists at least 1 Kafka cluster (`mcp-cluster` in `strimzi-kafka`)
- [ ] If `--mirror-maker` deployed: also lists `mcp-cluster-mirror` in `strimzi-kafka-mirror`
- [ ] Each cluster entry includes: name, namespace, `readiness`, broker count
- [ ] `mcp-cluster` shows 6 brokers (broker-np1: 3 + broker-np2: 3)
- [ ] `readiness` values are one of: Ready, NotReady, Error, Unknown, Paused, Reconciling

### T1.2 - Fleet Overview (namespace-scoped)

```
Tool: get_kafka_fleet_overview
Parameters: { "namespace": "strimzi-kafka" }
```

**Expected:**
- [ ] Returns only `mcp-cluster`
- [ ] `mcp-cluster-mirror` is NOT listed (it is in `strimzi-kafka-mirror`)
- [ ] If `--mirror-maker`: `mcp-cluster` has `mirror_maker_count: 1` (the MM2 lives in `strimzi-mirror-maker`), the same as in T1.1
- [ ] With the default cluster-wide RBAC: no `namespace_local_resources` and no `resource_errors`
- [ ] *(Only with namespace-scoped RBAC, as set up by `NamespaceScopedRbacST`)* `namespace_local_resources` is `["KafkaConnect", "KafkaBridge", "KafkaMirrorMaker2"]`, and the counts include only resources in `strimzi-kafka`

### T1.3 - List Kafka Clusters (all)

```
Tool: list_kafka_clusters
Parameters: {}
```

**Expected:**
- [ ] Returns array containing `mcp-cluster` (namespace: `strimzi-kafka`)
- [ ] If `--mirror-maker` deployed: also contains `mcp-cluster-mirror` (namespace: `strimzi-kafka-mirror`)
- [ ] Each object has: name, namespace, `readiness`, `kafka_version` (`4.3.1`), listeners
- [ ] Each entry includes: `running_kafka_version`, `kafka_metadata_version`, `operator_last_successful_version`, `cluster_id`
- [ ] Each entry includes: `cluster_security` (encryption, authentication); the values describe the internal cluster communication (`strimzi-tls`/`strimzi-mtls`) even though `mcp-cluster` has a plain client listener
- [ ] `auto_rebalance` is absent (Strimzi only sets `status.autoRebalance` when `spec.cruiseControl.autoRebalance` is configured, which the dev cluster does not do)
- [ ] Each entry includes: `reconciliation` (generation, observed_generation, up_to_date)

### T1.4 - List Kafka Clusters (namespace-scoped)

```
Tool: list_kafka_clusters
Parameters: { "namespace": "strimzi-kafka" }
```

**Expected:**
- [ ] Returns only `mcp-cluster`
- [ ] Namespace field is `strimzi-kafka`

### T1.5 - Cluster Overview (mcp-cluster)

```
Tool: get_strimzi_kafka_cluster_overview
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Cluster status is Ready
- [ ] Node pools section lists 3 pools: `controller-np` (3 controllers), `broker-np1` (3 brokers), `broker-np2` (3 brokers)
- [ ] Topics section shows count >= 1 (at least `mcp-test-topic` if test-clients deployed)
- [ ] Users section shows count >= 3 (`mcp-scram-user`, `mcp-tls-user`, `mcp-admin-user`)
- [ ] If `--connect` deployed: KafkaConnect section lists `mcp-connect`
- [ ] If `--bridge` deployed: KafkaBridge section lists `mcp-bridge`
- [ ] Strimzi operator info references `strimzi-cluster-operator`
- [ ] `warnings` is absent (every lookup succeeded)

### T1.6 - Cluster Overview (nonexistent)

```
Tool: get_strimzi_kafka_cluster_overview
Parameters: { "clusterName": "nonexistent-cluster-xyz" }
```

**Expected:**
- [ ] Returns descriptive error (not a stack trace)

---

## Phase 2: Kafka Cluster Tools

### T2.1 - Get Kafka Cluster Details

```
Tool: get_kafka_cluster
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Name: `mcp-cluster`, namespace: `strimzi-kafka`
- [ ] Kafka version: `4.3.1`
- [ ] 4 listeners returned (plain, tls, console and `route` or `external`), each with `name`, `type` and `bootstrap_address` (port, TLS and auth details are checked in T2.6 and T2.9):
  - `plain`: internal, `...-kafka-bootstrap.strimzi-kafka.svc:9092`
  - `tls`: internal, `...-kafka-bootstrap.strimzi-kafka.svc:9093`
  - `[OpenShift]` `route`: route, `<route host>:443`
  - `[kind]` `external`: nodeport, `<node address>:<node port>`
  - `console`: internal, `...-kafka-bootstrap.strimzi-kafka.svc:9777`
- [ ] `authorization_enabled` is `true` (the authorization type `simple` is checked in T2.9)
- [ ] `authentication_enabled` is `true` and `unauthenticated_listeners` is `["plain"]` (the only listener without authentication)
- [ ] Conditions section shows Ready condition
- [ ] `running_kafka_version` present and matches `4.3.1` (or a patch thereof)
- [ ] `kafka_metadata_version` present (non-null string, `4.3-IV0`)
- [ ] `operator_last_successful_version` present
- [ ] `cluster_id` present and non-empty
- [ ] `auto_rebalance` absent (autoRebalance is not configured on the dev cluster)
- [ ] `cluster_security` present: `encryption` (`strimzi-tls`) and `authentication` (`strimzi-mtls`) fields populated
- [ ] `reconciliation` present: `generation` and `observed_generation` are equal, `up_to_date` is `true`

### T2.2 - Get Kafka Cluster (with explicit namespace)

```
Tool: get_kafka_cluster
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka" }
```

**Expected:**
- [ ] Same result as T2.1
- [ ] Namespace in response is `strimzi-kafka`

### T2.3 - Get Kafka Cluster (nonexistent)

```
Tool: get_kafka_cluster
Parameters: { "clusterName": "nonexistent-cluster-xyz" }
```

**Expected:**
- [ ] Returns descriptive error indicating cluster not found: `-32002`, message `Kafka cluster 'nonexistent-cluster-xyz' not found in any namespace. Call list_kafka_clusters to see the available names.`, the same sentence (without the period) in `error.data.remediation`
- [ ] With `"namespace": "strimzi-kafka"` the message and remediation add `, or omit namespace to search all namespaces`
- [ ] No stack trace in response

### T2.4 - Get Kafka Cluster (wrong namespace)

```
Tool: get_kafka_cluster
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka-mirror" }
```

**Expected:**
- [ ] Returns error (mcp-cluster does not exist in strimzi-kafka-mirror)

### T2.5 - Get Bootstrap Servers

```
Tool: get_kafka_bootstrap_servers
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns bootstrap addresses for 4 listeners
- [ ] `plain` listener: `mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9092`
- [ ] `tls` listener: `mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9093`
- [ ] `console` listener: `mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9777`
- [ ] `[OpenShift]` `route` listener: external route address on port 443 (OpenShift route; 9666 is the listener's internal port)
- [ ] `[kind]` `external` listener: NodePort address (node address and the allocated node port)

### T2.6 - Get Cluster Certificates (all)

```
Tool: get_kafka_cluster_certificates
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns cluster CA certificate info
- [ ] Certificate is not expired
- [ ] No private key material exposed
- [ ] The response has the cluster CA and clients CA certificates, plus `listener_authentication` for every listener (TLS listeners are `tls`, `console` and `route`/`external`); certificate data is not repeated per listener
- [ ] `cluster_ca_policy` present: `renewal_days`, `validity_days`, `generate_certificate_authority`, `certificate_expiration_policy`, `calculated_renewal_date` all populated (effective values with Strimzi defaults applied; `defaulted_fields` lists the ones not set in the spec)
- [ ] `clients_ca_policy` present: same sub-fields as `cluster_ca_policy` (present even when `spec.clientsCa` is omitted)
- [ ] The dev Kafka manifests set neither `spec.clusterCa` nor `spec.clientsCa`, so both policies report the Strimzi defaults (`validity_days: 365`, `renewal_days: 30`, `generate_certificate_authority: true`, `certificate_expiration_policy: renew-certificate`) and `defaulted_fields` is `["validity_days", "renewal_days", "generate_certificate_authority", "certificate_expiration_policy"]`

### T2.7 - Get Cluster Certificates (specific listener)

```
Tool: get_kafka_cluster_certificates
Parameters: { "clusterName": "mcp-cluster", "listenerName": "tls" }
```

**Expected:**
- [ ] Returns certificate info specific to the `tls` listener

### T2.7b - Get Cluster Policies

```
Tool: get_kafka_cluster_policies
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] `cluster_name` matches "mcp-cluster"
- [ ] `pod_disruption_budgets` array contains PDBs created for Kafka components
- [ ] `network_policies` array contains NetworkPolicies created for Kafka components

### T2.7c - Get Cluster PersistentVolumeClaims

```
Tool: get_kafka_pvcs
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] `cluster_name` matches "mcp-cluster"
- [ ] `pvcs` array contains PVCs with phase `Bound`, storage class, requested/actual capacity, volume name, and `allow_volume_expansion`

### T2.7d - Get StrimziPodSets (rolling update state)

```
Tool: get_strimzi_pod_sets
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] `count` is 3 and `items` has 3 StrimziPodSets (one per node pool: `mcp-cluster-controller-np`, `mcp-cluster-broker-np1`, `mcp-cluster-broker-np2`)
- [ ] Each item has `cluster` equal to "mcp-cluster" and the correct `namespace`
- [ ] Each item reports `pods_count`, `ready_pods`, and `current_pods` equal to 3 (cluster is healthy and fully rolled out)
- [ ] `pod_revisions` is absent on every item in steady state (all pods share one revision; the map appears only during a rolling update)

### T2.8 - Get Cluster Pods

```
Tool: get_kafka_cluster_pods
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns 12 pods:
  - 3 controller pods (from `controller-np`)
  - 3 broker pods (from `broker-np1`)
  - 3 broker pods (from `broker-np2`)
  - 1 Entity Operator pod (contains topic-operator and user-operator containers)
  - 1 Cruise Control pod
  - 1 Kafka Exporter pod
- [ ] All pods are in Running status
- [ ] All pods are Ready
- [ ] Kafka node pods follow naming pattern `mcp-cluster-<pool>-<id>`
- [ ] Each Kafka node pod's `annotations` map includes `strimzi.io/revision` (non-null string)
- [ ] Each Kafka node pod's `annotations` map includes `strimzi.io/cluster-ca-cert-generation` and `strimzi.io/clients-ca-cert-generation` (e.g. `"0"`)
- [ ] Each Kafka node pod's `annotations` map includes `strimzi.io/server-cert-hash` with a real hash value (not `[REDACTED]`; a hash is not a secret)
- [ ] Non-Kafka pods (EO, CC, KE) carry their own Strimzi annotations; the CA generation / revision keys above are only guaranteed on Kafka node pods

### T2.9 - Get Cluster Config

```
Tool: get_kafka_cluster_config
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Contains config values from the Kafka CR:
  - `offsets.topic.replication.factor`: 3
  - `default.replication.factor`: 3
  - `min.insync.replicas`: 2
  - `log.retention.hours`: -1
  - `log.retention.bytes`: 128000000
  - `log.segment.bytes`: 64000000
- [ ] `authorization.type` is `simple`
- [ ] `listeners[]` carries per-listener details:
  - `plain`: port 9092, internal, tls=false, `auth_type`=none
  - `tls`: port 9093, internal, tls=true, `auth_type`=tls
  - `[OpenShift]` `route`: port 9666, route, tls=true, `auth_type`=tls
  - `[kind]` `external`: port 9666, nodeport, tls=true, `auth_type`=tls
  - `console`: port 9777, internal, tls=true, `auth_type`=scram-sha-512
- [ ] `tiered_storage` is absent (null fields are omitted; a `TieredStorageInfo` object appears only when the cluster configures tiered storage, which the dev cluster does not)
- [ ] `quotas` is absent (null fields are omitted; a `QuotasInfo` object appears only when a cluster-level quotas plugin is configured, which the dev cluster does not)

### T2.10 - Get Cluster Logs (basic)

```
Tool: get_kafka_cluster_logs
Parameters: { "clusterName": "mcp-cluster", "tailLines": 20 }
```

**Expected:**
- [ ] Returns log lines from broker pods
- [ ] Logs are grouped by pod name
- [ ] At most 20 lines per pod
- [ ] With the Loki provider (including OpenShift Logging with `MCP_LOG_LOKI_UNWRAP_JSON=true`, which `dev-deploy.sh --ocp --loki` sets), lines are log messages, not JSON records (no line starts with `{"@timestamp"`)

### T2.11 - Get Cluster Logs (filtered for errors)

```
Tool: get_kafka_cluster_logs
Parameters: {
  "clusterName": "mcp-cluster",
  "filter": "ERROR",
  "tailLines": 100,
  "sinceMinutes": 60
}
```

**Expected:**
- [ ] Only ERROR-level log lines returned (or empty if healthy cluster)
- [ ] Logs are from the last 60 minutes only
- [ ] Lines that contain `@` (for example a Java identity hash such as `DefaultKafkaPrincipalBuilder@6a38a832`) keep their full text; `://[REDACTED]@` appears only where the original line held `user:password@` credentials
- [ ] `RequestHeader(apiKey=...)` in broker or controller errors keeps the request type (for example `apiKey=BROKER_HEARTBEAT`), not `apiKey=[REDACTED]`
- [ ] With the Loki provider (including OpenShift Logging), lines are log messages, not JSON records, and every line contains `ERROR` in the message itself (not only in pod metadata)

### T2.11a - Get Cluster Logs (`errors` shortcut skips the JVM start line)

```
Tool: get_kafka_cluster_logs
Parameters: {
  "clusterName": "mcp-cluster",
  "filter": "errors",
  "tailLines": 200,
  "sinceMinutes": 1440
}
```

**Expected:**
- [ ] No returned line contains `-XX:+ExitOnOutOfMemoryError` (the start command of each Kafka pod). Without a filter, the same call can return that line, which is how to check the window covers a pod start. With the OpenSearch provider the start line is still returned (OpenSearch matches single words), but it is not counted in `error_count`
- [ ] `error_count` is at most `log_lines`, and `has_errors` equals `error_count > 0`
- [ ] Returned `INFO` lines that name an exception class (the shortcut cannot apply the level check) are not counted in `error_count`
- [ ] No `warnings` entry starts with `Filter ignored:`

### T2.12 - Get Cluster Logs (keyword search)

```
Tool: get_kafka_cluster_logs
Parameters: {
  "clusterName": "mcp-cluster",
  "keywords": ["partition", "leader"],
  "tailLines": 50
}
```

**Expected:**
- [ ] Only log lines containing "partition" or "leader" are returned

### T2.13 - Get Cluster Logs (specific pod)

```
Tool: get_kafka_cluster_logs
Parameters: {
  "clusterName": "mcp-cluster",
  "podNames": ["mcp-cluster-broker-np1-0"],
  "tailLines": 20
}
```

**Expected:**
- [ ] Only logs from `mcp-cluster-broker-np1-0` returned
- [ ] No logs from other pods

### T2.14 - Get Cluster Logs (no matching filter)

```
Tool: get_kafka_cluster_logs
Parameters: {
  "clusterName": "mcp-cluster",
  "filter": "ZZZZNONEXISTENTZZZZ",
  "tailLines": 100
}
```

**Expected:**
- [ ] Returns empty log output
- [ ] No error thrown

### T2.15 - Get Cluster Logs (single container)

```
Tool: get_kafka_cluster_logs
Parameters: {
  "clusterName": "mcp-cluster",
  "container": "kafka",
  "tailLines": 20
}
```

**Expected:**
- [ ] Returns log lines only from the 'kafka' container
- [ ] No logs from other containers (e.g., init containers)
- [ ] Logs are grouped by pod name
- [ ] At most 20 lines per pod
- [ ] With the Loki provider on OpenShift Logging (`dev-deploy.sh --ocp --loki`, which sets `MCP_LOG_LOKI_LABEL_CONTAINER=kubernetes_container_name`), log lines are returned, not `log_lines: 0`
- [ ] No `warnings` entry starting with `No log lines were returned for container` (the Loki and OpenSearch providers give that hint only when the container has no logs at all: none within `mcp.log.loki.max-lookback` for Loki, no document for OpenSearch)

**System test coverage:**
- Kubernetes provider: `KafkaClusterToolsST.testGetKafkaClusterLogsContainerSelector()`
- Loki provider: `LogsLokiToolsST.testGetKafkaClusterLogsContainerViaLoki()`
- OpenSearch provider: `LogsOpenSearchToolsST.testGetKafkaClusterLogsContainerViaOpenSearch()`

---

## Phase 3: KafkaTopic Tools

### T3.1 - List Topics

```
Tool: list_kafka_topics
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns paginated list of topics
- [ ] Contains `mcp-test-topic` (if test-clients deployed)
- [ ] Each topic has: name, partitions, replicas, status
- [ ] Internal Kafka topics managed by Connect/MM2 may also appear (e.g., `mcp-connect-offsets`)
- [ ] Each topic entry includes: `topic_id` (non-null Kafka topic ID: a UUID in Kafka's 22-character base64 form, e.g. `QOmFlRZ5Rn6wyWgelqDVew`, matching `status.topicId`), `topic_name` (actual Kafka topic name)
- [ ] Each topic entry includes: `conditions` list and `reconciliation` (generation, observed_generation, up_to_date)
- [ ] Each topic entry includes: `managed` flag (`false` only when annotated `strimzi.io/managed=false`)
- [ ] `replicas_change` is null/absent for topics not currently undergoing a replication factor change

### T3.2 - List Topics (paginated)

```
Tool: list_kafka_topics
Parameters: { "clusterName": "mcp-cluster", "limit": 2, "offset": 0 }
```

**Expected:**
- [ ] Returns at most 2 topics
- [ ] Response includes pagination metadata (total count, offset, limit)

### T3.3 - List Topics (page 2)

```
Tool: list_kafka_topics
Parameters: { "clusterName": "mcp-cluster", "limit": 2, "offset": 2 }
```

**Expected:**
- [ ] Returns the next page of topics (no overlap with T3.2)

### T3.3a - List Topics (name filter)

```
Tool: list_kafka_topics
Parameters: { "clusterName": "mcp-cluster", "nameFilter": "mcp-*" }
```

**Expected:**
- [ ] Every returned topic's `name` matches the glob (starts with `mcp-`)
- [ ] `total` reflects the filtered count (filter applied before pagination)

### T3.3b - List Topics (status filter)

```
Tool: list_kafka_topics
Parameters: { "clusterName": "mcp-cluster", "statusFilter": "READY" }
```

**Expected:**
- [ ] Every returned topic has `status` = `Ready`
- [ ] An invalid value (e.g. `statusFilter`: `Bogus`) returns an `isError` result ("unable to convert value"); only clients that validate arguments against the schema `enum` reject it before the call

### T3.3c - List Topics (unmanaged filter)

```
Tool: list_kafka_topics
Parameters: { "clusterName": "mcp-cluster", "statusFilter": "UNMANAGED" }
```

**Expected:**
- [ ] Returns only topics annotated `strimzi.io/managed=false` (each has `managed`: false)
- [ ] Empty result when no unmanaged topics exist

### T3.3d - List Topics (nonexistent cluster)

```
Tool: list_kafka_topics
Parameters: { "clusterName": "nonexistent-cluster-xyz" }
```

**Expected:**
- [ ] JSON-RPC error `-32002` with `error.data.category` `RESOURCE_NOT_FOUND` (not an empty list)
- [ ] Message names `nonexistent-cluster-xyz`, no stack trace

### T3.4 - Get Topic Details (mcp-test-topic)

> Requires: `--test-clients`

```
Tool: get_kafka_topic
Parameters: { "clusterName": "mcp-cluster", "topicName": "mcp-test-topic" }
```

**Expected:**
- [ ] Name: `mcp-test-topic`
- [ ] Partitions: 3
- [ ] Replicas: 3
- [ ] Status condition shows Ready
- [ ] `topic_id` present and non-empty (UUID assigned by Kafka)
- [ ] `topic_name` present (equals `mcp-test-topic` unless a custom `spec.topicName` is set)
- [ ] `replicas_change` is null/absent (no RF change in progress)
- [ ] `conditions` list present with at least one Ready condition
- [ ] `reconciliation.up_to_date` is `true` (generation == observed_generation)

### T3.5 - Get Topic (nonexistent)

```
Tool: get_kafka_topic
Parameters: { "clusterName": "mcp-cluster", "topicName": "nonexistent-topic-xyz" }
```

**Expected:**
- [ ] Returns error or empty response indicating topic not found

### T3.5a - Get Topic (Kafka name that is not a Kubernetes name)

```
Tool: get_kafka_topic
Parameters: { "clusterName": "mcp-cluster", "topicName": "__consumer_offsets" }
```

**Expected:**
- [ ] Not rejected as an invalid name; returns the KafkaTopic managing `__consumer_offsets` if one exists, otherwise "not found"
- [ ] A topic whose `spec.topicName` contains `_` or uppercase letters is returned when queried by that Kafka name
- [ ] A topic that exists in two namespaces queried without `namespace` returns an ambiguity error listing both namespaces

### T3.5b - Get Topic (wrong cluster)

> Requires: `--test-clients`

```
Tool: get_kafka_topic
Parameters: { "clusterName": "mcp-cluster-mirror", "topicName": "mcp-test-topic" }
```

**Expected:**
- [ ] Not-found error whose message contains `Only cluster 'mcp-cluster-mirror' was searched; the topic exists in cluster(s) 'mcp-cluster' (namespace ...)` with no topic details (partitions, config) in the error
- [ ] When the topic exists in more than five clusters, the message lists five and an `and N more` tail
- [ ] On an estate with more than 2000 KafkaTopics, the plain not-found error is returned without the cluster hint

### T3.11 - Paused and stale reconciliation reports `Paused` / `Reconciling`

> Requires: `--test-clients`. Applies to both `[OpenShift]` and `[kind]`; use `oc` in place of `kubectl` on OpenShift. Restore the topic afterwards.

```
kubectl -n strimzi-kafka annotate kafkatopic mcp-test-topic strimzi.io/pause-reconciliation=true
Tool: get_kafka_topic
Parameters: { "clusterName": "mcp-cluster", "topicName": "mcp-test-topic" }
Tool: list_kafka_topics
Parameters: { "clusterName": "mcp-cluster", "statusFilter": "PAUSED" }
kubectl -n strimzi-kafka annotate kafkatopic mcp-test-topic strimzi.io/pause-reconciliation-
```

**Expected:**
- [ ] While annotated, `get_kafka_topic` returns `status: "Paused"` (not `Ready`) and `list_kafka_topics` with `PAUSED` returns the topic; `READY` does not
- [ ] After removing the annotation the status returns to `Ready` once the operator reconciles
- [ ] `get_kafka_fleet_overview` / `get_strimzi_kafka_cluster_overview` do not count the paused topic as ready
- [ ] `Reconciling`: KafkaTopics are reconciled by the Topic Operator in the Entity Operator pod, so scale it to 0 (`kubectl -n strimzi-kafka scale deploy mcp-cluster-entity-operator --replicas=0`), bump the spec (`kubectl -n strimzi-kafka patch kafkatopic mcp-test-topic --type merge -p '{"spec":{"config":{"retention.ms":"7200000"}}}'`), and call `get_kafka_topic`: `status: "Reconciling"`, `reconciliation.up_to_date: false`. Restore with `kubectl -n strimzi-kafka patch kafkatopic mcp-test-topic --type merge -p '{"spec":{"config":{"retention.ms":null}}}'` and `kubectl -n strimzi-kafka scale deploy mcp-cluster-entity-operator --replicas=1`; the status returns to `Ready` after the Entity Operator is back (the cluster operator may restore the replica count itself within its reconciliation interval)

---

## Phase 4: KafkaNodePool Tools

### T4.1 - List Node Pools

```
Tool: list_kafka_node_pools
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns exactly 3 node pools:
  - `controller-np`: role=controller, replicas=3
  - `broker-np1`: role=broker, replicas=3
  - `broker-np2`: role=broker, replicas=3
- [ ] Each entry includes: `node_ids` (list of assigned node ID integers), `status_replicas` (actual running replicas), `status_roles` (roles from status)
- [ ] Each entry includes: `conditions` list and `ready` boolean
- [ ] Each entry includes: `reconciliation` (generation, observed_generation, up_to_date)

### T4.1a - List Node Pools (nonexistent cluster)

```
Tool: list_kafka_node_pools
Parameters: { "clusterName": "nonexistent-cluster-xyz" }
```

**Expected:**
- [ ] JSON-RPC error `-32002` with `error.data.category` `RESOURCE_NOT_FOUND` (not an empty list)
- [ ] Message names `nonexistent-cluster-xyz`, no stack trace

### T4.2 - Get Node Pool (controller)

```
Tool: get_kafka_node_pool
Parameters: { "clusterName": "mcp-cluster", "nodePoolName": "controller-np" }
```

**Expected:**
- [ ] Roles: `[controller]`
- [ ] Replicas: 3
- [ ] Storage: JBOD with 1 volume, 10Gi persistent-claim; `volumes` lists 1 entry (id 0, `persistent-claim`, `10Gi`)
- [ ] `node_ids` contains exactly 3 integers (controller node IDs)
- [ ] `status_replicas` is 3
- [ ] `status_roles` is `[controller]`
- [ ] `ready` is `true`
- [ ] `conditions` list present (Strimzi sets no Ready condition on KafkaNodePool, so it is empty or holds warnings only)
- [ ] `reconciliation.up_to_date` is `true`

### T4.3 - Get Node Pool (broker)

```
Tool: get_kafka_node_pool
Parameters: { "clusterName": "mcp-cluster", "nodePoolName": "broker-np1" }
```

**Expected:**
- [ ] Roles: `[broker]`
- [ ] Replicas: 3
- [ ] Storage: JBOD with 2 volumes, each 50Gi persistent-claim; `storage_size` is `100Gi` (the total) and `volumes` lists 2 entries (ids 0 and 1, `persistent-claim`, `50Gi`)
- [ ] `node_ids` contains exactly 3 integers (broker node IDs, distinct from `controller-np`)
- [ ] `status_replicas` is 3
- [ ] `status_roles` is `[broker]`
- [ ] `ready` is `true`
- [ ] `conditions` list present (empty or warnings only, as for T4.2)
- [ ] `reconciliation.up_to_date` is `true`

### T4.4 - Get Node Pool Pods

```
Tool: get_kafka_node_pool_pods
Parameters: { "clusterName": "mcp-cluster", "nodePoolName": "broker-np1" }
```

**Expected:**
- [ ] Returns exactly 3 pods
- [ ] All pods are Running and Ready
- [ ] Pod names contain `broker-np1`
- [ ] Each pod's `annotations` map includes `strimzi.io/revision`, `strimzi.io/cluster-ca-cert-generation`, `strimzi.io/clients-ca-cert-generation` and `strimzi.io/server-cert-hash` (all non-null, the hash not `[REDACTED]`; these are Kafka broker pods)

### T4.5 - Get Node Pool (nonexistent)

```
Tool: get_kafka_node_pool
Parameters: { "clusterName": "mcp-cluster", "nodePoolName": "nonexistent-pool" }
```

**Expected:**
- [ ] Returns error indicating node pool not found

### T4.6 - Diagnose Node Pool

```
Tool: diagnose_kafka_node_pool
Parameters: { "nodePoolName": "broker-np1", "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] `node_pool.name` is `broker-np1`, `node_pool.cluster` is `mcp-cluster`
- [ ] `node_pool.ready` is `true`
- [ ] `pods` section present with pod health for the pool
- [ ] `pvcs` is an array (PVC storage binding status)
- [ ] `steps_completed` contains `node_pool` and `pods`
- [ ] Phase 2 areas (`pvcs`, `events`, `logs`) appear in `steps_completed` or `steps_failed`
- [ ] With a Sampling-capable client: `analysis` is present; without one it is omitted
- [ ] `timestamp` and `message` are present
- [ ] On a healthy pool, `logs.has_errors` is `false` and `logs.error_count` is `0`: the JVM start line (`-XX:+ExitOnOutOfMemoryError`) and `INFO` lines that name an exception class are not counted. If it is `true`, every counted line has an `ERROR`/`FATAL` level, is a `WARN` line naming an exception, or is a stack-trace line

### T4.7 - Diagnose Node Pool (not found)

```
Tool: diagnose_kafka_node_pool
Parameters: { "nodePoolName": "nonexistent-pool" }
```

**Expected:**
- [ ] JSON-RPC error `-32002` with `error.data.category` `RESOURCE_NOT_FOUND`
- [ ] Message names `nonexistent-pool`, no stack trace

---

## Phase 5: KafkaUser Tools

### T5.1 - List Users (all)

```
Tool: list_kafka_users
Parameters: {}
```

**Expected:**
- [ ] Returns at least 3 users: `mcp-scram-user`, `mcp-tls-user`, `mcp-admin-user`
- [ ] If `--test-clients`: also `mcp-test-client`
- [ ] If `--connect`: also `mcp-connect-user`
- [ ] If `--bridge`: also `mcp-bridge-user`
- [ ] If `--mirror-maker`: also `mm2-user`
- [ ] Each user has: name, namespace, authentication type, status

### T5.2 - List Users (by cluster)

```
Tool: list_kafka_users
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns only users labeled with `strimzi.io/cluster: mcp-cluster`
- [ ] All users are in namespace `strimzi-kafka`

### T5.2a - List Users (nonexistent cluster)

```
Tool: list_kafka_users
Parameters: { "clusterName": "nonexistent-cluster-xyz" }
```

**Expected:**
- [ ] JSON-RPC error `-32002` with `error.data.category` `RESOURCE_NOT_FOUND` (not an empty list)
- [ ] Message names `nonexistent-cluster-xyz`, no stack trace

### T5.3 - Get User (SCRAM with quotas)

```
Tool: get_kafka_user
Parameters: { "userName": "mcp-scram-user" }
```

**Expected:**
- [ ] Authentication type: `scram-sha-512`
- [ ] ACLs present:
  - Topic `orders-` (prefix pattern): Read, Write, Describe
  - Group `order-consumers`: Read
- [ ] Quotas present:
  - producerByteRate: 1048576
  - consumerByteRate: 2097152
  - requestPercentage: 55
- [ ] Status conditions present

### T5.4 - Get User (TLS)

```
Tool: get_kafka_user
Parameters: { "userName": "mcp-tls-user" }
```

**Expected:**
- [ ] Authentication type: `tls`
- [ ] ACLs: Read/Describe on all topics, Read on all groups
- [ ] No quotas configured

### T5.5 - Get User (admin with overpermissive ACLs)

```
Tool: get_kafka_user
Parameters: { "userName": "mcp-admin-user" }
```

**Expected:**
- [ ] Authentication type: `scram-sha-512`
- [ ] ACLs: All operations on all topics, groups, and cluster resources
- [ ] No quotas configured

### T5.6 - Get User (nonexistent)

```
Tool: get_kafka_user
Parameters: { "userName": "nonexistent-user-xyz" }
```

**Expected:**
- [ ] Returns error indicating user not found

### T5.7 - Get User ACLs Matrix (topics, default)

```
Tool: get_kafka_user_acls_matrix
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] `resource_type` defaults to `topic`
- [ ] `matrix` has a `*` entry aggregating the admin and TLS users' wildcard topic grants (plus `mm2-user` with `All` when `--mirror-maker` is deployed)
- [ ] `matrix` has a `test-`/`orders-`-prefixed entry rendered with a trailing `*` (prefix pattern)
- [ ] `broad_grants` flags the admin user's `*` grant as `"wildcard resource, All operations"` and the TLS user's `*` grant as `"wildcard resource"`; with `--mirror-maker`, `mm2-user`'s `*` grant is also flagged as `"wildcard resource, All operations"`
- [ ] `resource_count`, `principal_count`, and `message` are consistent with the matrix contents

### T5.8 - Get User ACLs Matrix (invalid resourceType)

```
Tool: get_kafka_user_acls_matrix
Parameters: { "clusterName": "mcp-cluster", "resourceType": "bogus" }
```

**Expected:**
- [ ] Returns a tool error -- `resourceType` is a schema enum (`AclResourceType`), so the framework rejects an unknown value before the tool runs
- [ ] The error response contains no stack trace

### T5.9 - Get User ACLs Matrix (cluster)

> The schema enum is upper-case (`CLUSTER`); the server also accepts lower-case.

```
Tool: get_kafka_user_acls_matrix
Parameters: { "clusterName": "mcp-cluster", "resourceType": "CLUSTER" }
```

**Expected:**
- [ ] `matrix` has a single `kafka-cluster` entry with `mcp-admin-user: [All]` (plus `mm2-user: [Alter, Create, Describe]` when `--mirror-maker` is deployed)
- [ ] `broad_grants` flags `mcp-admin-user` as `"cluster-level access, All operations"`; with `--mirror-maker`, `mm2-user` is flagged as `"cluster-level access"` (its `Alter` lets it manage ACLs)
- [ ] No other principal is flagged (read-only cluster grants such as `Describe` alone are not flagged; covered by `KafkaUserServiceTest`)

### T5.10 - Get User ACLs Matrix (nonexistent cluster)

```
Tool: get_kafka_user_acls_matrix
Parameters: { "clusterName": "nonexistent-cluster-xyz" }
```

**Expected:**
- [ ] JSON-RPC error `-32002` with `error.data.category` `RESOURCE_NOT_FOUND` (not an empty matrix)
- [ ] Message names `nonexistent-cluster-xyz`, no stack trace

### T5.11 - Paused reconciliation reports `Paused`

> Applies to both `[OpenShift]` and `[kind]`.

```
kubectl -n strimzi-kafka annotate kafkauser mcp-scram-user strimzi.io/pause-reconciliation=true
Tool: get_kafka_user
Parameters: { "userName": "mcp-scram-user" }
kubectl -n strimzi-kafka annotate kafkauser mcp-scram-user strimzi.io/pause-reconciliation-
```

**Expected:**
- [ ] While annotated the status is `Paused`; after removal it returns to `Ready`
- [ ] The same applies to the Kafka cluster (`get_kafka_cluster`, fleet overview counts it under `status_distribution.paused` and warns; `assess_upgrade_readiness` lists a `reconciliation` BLOCKER for `Paused`; a `Reconciling` cluster gives a `reconciliation` WARNING and a `CONDITIONAL` verdict) -- only try this on a cluster you can leave unreconciled for a minute

---

## Phase 6: Strimzi Operator Tools

### T6.1 - List Operators

```
Tool: list_strimzi_operators
Parameters: {}
```

**Expected:**
- [ ] Returns at least 1 operator: `strimzi-cluster-operator` in namespace `strimzi`
- [ ] Entry includes: name, namespace, replicas, ready status

### T6.2 - Get Operator

```
Tool: get_strimzi_operator
Parameters: { "operatorName": "strimzi-cluster-operator" }
```

**Expected:**
- [ ] Name: `strimzi-cluster-operator`, namespace: `strimzi`
- [ ] Deployment is ready (available replicas match desired)
- [ ] `version` is `1.3.1`

### T6.3 - Get Operator (namespace-scoped)

```
Tool: get_strimzi_operator
Parameters: { "operatorName": "strimzi-cluster-operator", "namespace": "strimzi" }
```

**Expected:**
- [ ] Same result as T6.2

### T6.4 - Get Operator Logs

```
Tool: get_strimzi_operator_logs
Parameters: { "tailLines": 50, "sinceMinutes": 30 }
```

**Expected:**
- [ ] Returns operator log lines
- [ ] Logs show reconciliation activity for `mcp-cluster`
- [ ] At most 50 lines returned
- [ ] Negative case: with `"container": "no-such-container"` the result never contains lines of another container (an empty result, with a hint where the log provider can tell, or an error). The operator pod has a single container, so the positive case alone cannot show that narrowing works

### T6.5 - Get Operator Logs (filtered for errors)

```
Tool: get_strimzi_operator_logs
Parameters: { "filter": "ERROR", "tailLines": 100 }
```

**Expected:**
- [ ] Only ERROR-level log lines returned. A freshly started operator logs real ERROR lines, so expect a non-empty result; do not expect an empty one on a healthy operator
- [ ] Those ERROR lines are counted: `has_errors` is `true` and `error_count` is greater than 0 whenever lines are returned

### T6.5a - Get Operator Logs (single container)

```
Tool: get_strimzi_operator_logs
Parameters: { "container": "strimzi-cluster-operator", "tailLines": 50 }
```

**Expected:**
- [ ] Returns log lines only from the 'strimzi-cluster-operator' container
- [ ] At most 50 lines returned

### T6.6 - Get Operator Pod

> Note: `get_strimzi_operator` (T6.2) does not return the pod name. Take it from `operator_pods` in the
> `get_strimzi_operator_logs` result (T6.4), or from `kubectl get pods -n strimzi`
> (e.g., `strimzi-cluster-operator-<suffix>`).

```
Tool: get_strimzi_operator_pod
Parameters: { "namespace": "strimzi", "podName": "<operator-pod-name>", "sections": "full" }
```

**Expected:**
- [ ] Returns detailed pod info: containers, volumes, conditions (without `sections` the tool returns a summary only)
- [ ] `env_vars` lists every variable name; a variable set with `valueFrom` has `value_from` (for example `fieldRef:metadata.namespace`) and no `value`

### T6.6a - Get Operator Pod (Entity Operator)

> Take the pod name from `kubectl -n strimzi-kafka get pods -l strimzi.io/component-type=entity-operator`
> (e.g., `mcp-cluster-entity-operator-<suffix>`).

```
Tool: get_strimzi_operator_pod
Parameters: { "namespace": "strimzi-kafka", "podName": "<entity-operator-pod-name>", "sections": "env" }
```

**Expected:**
- [ ] Success: one pod with the Topic Operator and User Operator containers (`topic-operator`, `user-operator`, whichever the Kafka CR enables) and their `env_vars`

### T6.6b - Get Operator Pod (not an operator pod)

Run once for each pod: a Kafka broker (`kubectl -n strimzi-kafka get pods -l strimzi.io/broker-role=true`), the Drain
Cleaner pod (`kubectl -n strimzi-drain-cleaner get pods`) and a system pod (`kubectl -n kube-system get pods`, for
example `etcd-<node>` on kind or a `kube-apiserver-*`/DNS pod on OpenShift; `[OpenShift]` system pods live in
`openshift-*` namespaces, use one the server's ServiceAccount can read).

```
Tool: get_strimzi_operator_pod
Parameters: { "namespace": "<namespace>", "podName": "<pod-name>", "sections": "env" }
```

**Expected:**
- [ ] Protocol error `-32002` with `category: RESOURCE_NOT_FOUND`, `resource_kind: Strimzi operator pod` and the pod name; no pod data in the response
- [ ] A pod name that does not exist gives the same error
- [ ] A pod in a namespace the server cannot read gives a failed tool response naming the 403, not pod data

### T6.6c - Get Operator Pod (env values redacted by name)

Fixture: a pod labelled as an Entity Operator that carries a seeded fake secret, deleted afterwards. It does not have the
`strimzi.io/cluster` label, so it does not mix into the Entity Operator log and event tools.

```
kubectl -n strimzi-kafka apply -f - <<'YAML'
apiVersion: v1
kind: Pod
metadata:
  name: mcp-env-redaction-probe
  labels:
    strimzi.io/component-type: entity-operator
spec:
  restartPolicy: Never
  containers:
    - name: probe
      image: busybox:1.36
      command: ["sh", "-c", "sleep 3600"]
      env:
        - { name: DB_PASSWORD, value: probe-hunter2 }
        - { name: STRIMZI_WEBHOOK_TOKEN, value: probe-token-value }
        - { name: LOG_LEVEL, value: INFO }
        - { name: CLUSTER_CA_SECRET_NAME, value: my-ca }
        - { name: STRIMZI_IMAGE_PULL_SECRETS, value: regcred }
        - { name: KEYSTORE_PASSWORD_FILE, value: /etc/keystore/password }
        - name: ADMIN_PASSWORD
          valueFrom: { secretKeyRef: { name: admin-secret, key: password, optional: true } }
YAML
# cleanup
kubectl -n strimzi-kafka delete pod mcp-env-redaction-probe
```

```
Tool: get_strimzi_operator_pod
Parameters: { "namespace": "strimzi-kafka", "podName": "mcp-env-redaction-probe", "sections": "env" }
```

**Expected:**
- [ ] `DB_PASSWORD` and `STRIMZI_WEBHOOK_TOKEN` have `value: "[REDACTED]"`; `probe-hunter2` and `probe-token-value` appear nowhere in the response
- [ ] `LOG_LEVEL` (`INFO`), `CLUSTER_CA_SECRET_NAME` (`my-ca`), `STRIMZI_IMAGE_PULL_SECRETS` (`regcred`) and `KEYSTORE_PASSWORD_FILE` (`/etc/keystore/password`) keep their values
- [ ] `ADMIN_PASSWORD` has no `value` and `value_from: secretKeyRef:admin-secret/password`

---

### T6.7 - Get Operator Config

```
Tool: get_strimzi_operator_config
Parameters: { "operatorName": "strimzi-cluster-operator", "namespace": "strimzi" }
```

**Expected:**
- [ ] Returns `watched_namespaces` / `watches_all_namespaces`, `operation_timeout_ms`, `full_reconciliation_interval_ms`, `leader_election_enabled`
- [ ] `feature_gates` is present only when `STRIMZI_FEATURE_GATES` is set (empty on the dev operator, so absent)
- [ ] `supported_kafka_versions` is a non-empty list parsed from `STRIMZI_KAFKA_IMAGES`
- [ ] `config` contains operator environment variables, with `valueFrom` entries encoded as descriptive reference strings
- [ ] A variable whose name names a secret has the value `[REDACTED]` (the dev operator has none; T6.6c covers the rule on a pod)
- [ ] Omitting `operatorName` auto-discovers the operator and returns the same result

---

### T6.8 - Get Operator Config (not found)

```
Tool: get_strimzi_operator_config
Parameters: { "operatorName": "non-existent-operator", "namespace": "strimzi" }
```

**Expected:**
- [ ] Protocol error `-32002` with `category: RESOURCE_NOT_FOUND` naming the operator

### T6.9 - Get Operator (Deployment that is not a Cluster Operator)

Run for both tools and both Deployments: `mcp-cluster-entity-operator` in `strimzi-kafka`, and `strimzi-drain-cleaner` in
`strimzi-drain-cleaner`.

```
Tool: get_strimzi_operator
Parameters: { "operatorName": "mcp-cluster-entity-operator", "namespace": "strimzi-kafka" }

Tool: get_strimzi_operator_config
Parameters: { "operatorName": "strimzi-drain-cleaner", "namespace": "strimzi-drain-cleaner" }
```

**Expected:**
- [ ] Protocol error `-32002` with `category: RESOURCE_NOT_FOUND` naming the Deployment; no Deployment data or env values in the response

### T6.10 - Custom operator discovery selector (optional, changes the server Deployment)

The default selector is `app=strimzi`. Label the operator Deployment with an extra label (a metadata change, the operator
pod does not restart) and point the server at it:

```
kubectl -n strimzi label deploy strimzi-cluster-operator mcp-test/selector=custom
kubectl -n streamshub-mcp set env deploy/streamshub-mcp-strimzi MCP_STRIMZI_OPERATOR_SELECTOR=mcp-test/selector=custom
kubectl -n streamshub-mcp rollout status deploy/streamshub-mcp-strimzi --timeout=300s
kubectl -n streamshub-mcp logs deploy/streamshub-mcp-strimzi | grep "label selector"
```

```
Tool: list_strimzi_operators
Parameters: {}

Tool: get_strimzi_operator_config
Parameters: {}
```

**Expected:**
- [ ] The startup log reads `Discovering Strimzi Cluster Operator Deployments with label selector 'mcp-test/selector=custom'`
- [ ] `list_strimzi_operators` returns `strimzi-cluster-operator`, and `get_strimzi_operator_config` without arguments auto-discovers it
- [ ] With `MCP_STRIMZI_OPERATOR_SELECTOR=mcp-test/selector=other`, `list_strimzi_operators` returns an empty list
- [ ] A Deployment that matches the selector but whose pod template has no `strimzi.io/kind=cluster-operator` label (such as a standalone Topic Operator) is not listed by `list_strimzi_operators`, and `get_strimzi_operator` for it returns `-32002`
- [ ] With `MCP_STRIMZI_OPERATOR_SELECTOR=app!=strimzi` the server does not start; the log names `mcp.strimzi.operator.selector` and says `!=` is not supported

Cleanup:

```
kubectl -n streamshub-mcp set env deploy/streamshub-mcp-strimzi MCP_STRIMZI_OPERATOR_SELECTOR-
kubectl -n streamshub-mcp rollout status deploy/streamshub-mcp-strimzi --timeout=300s
kubectl -n strimzi label deploy strimzi-cluster-operator mcp-test/selector-
```

---

## Phase 7: Strimzi Events

### T7.1 - Get Events for Kafka Cluster

```
Tool: get_strimzi_events
Parameters: { "resourceName": "mcp-cluster", "resourceKind": "Kafka" }
```

**Expected:**
- [ ] Returns Kubernetes events related to `mcp-cluster`
- [ ] Events grouped by resource: pods and PVCs (a Kafka CR group appears only if the CR itself has events; Strimzi usually emits none)
- [ ] Each event has: `last_time`, reason, message, type (Normal/Warning), including scheduler `Scheduled`/`FailedScheduling` events

### T7.2 - Get Events (time-scoped)

```
Tool: get_strimzi_events
Parameters: {
  "resourceName": "mcp-cluster",
  "resourceKind": "Kafka",
  "sinceMinutes": 60
}
```

> Precondition: the cluster is older than the window. On a younger cluster, use a smaller `sinceMinutes` (for example 10), or the check for older events cannot fail.

**Expected:**
- [ ] Only events from the last 60 minutes
- [ ] Scheduler `Scheduled`/`FailedScheduling` events older than the window are absent
- [ ] With `"sinceMinutes": 1` on a quiet cluster, `total_events` is 0 and `message` is `No events found for resource 'mcp-cluster' in the last 1 minute`

### T7.3 - Get Events for Operator

```
Tool: get_strimzi_events
Parameters: { "resourceName": "strimzi-cluster-operator", "resourceKind": "StrimziOperator" }
```

**Expected:**
- [ ] Returns events for the operator deployment in namespace `strimzi`

### T7.4 - Get Events (nonexistent resource)

```
Tool: get_strimzi_events
Parameters: { "resourceName": "nonexistent-xyz", "resourceKind": "Kafka" }
```

**Expected:**
- [ ] Returns empty events list or descriptive error
- [ ] No stack trace

### T7.5 - Get Events (invalid kind)

```
Tool: get_strimzi_events
Parameters: { "resourceName": "mcp-cluster", "resourceKind": "InvalidKind" }
```

**Expected:**
- [ ] Returns validation error `Unsupported resourceKind 'InvalidKind'` listing the supported kinds (not "resourceKind is required")
- [ ] `"resourceKind": "kafka"` works (kinds are case-insensitive)

---

## Phase 8: KafkaRebalance Tools

> **Note:** No KafkaRebalance CR is deployed by dev manifests. Cruise Control is enabled
> on `mcp-cluster` so the tools should work, but return empty lists.

### T8.1 - List Rebalances (empty)

```
Tool: list_kafka_rebalances
Parameters: {}
```

**Expected:**
- [ ] Returns empty list (no KafkaRebalance CRs deployed)
- [ ] No error thrown

### T8.2 - List Rebalances (by cluster, empty)

```
Tool: list_kafka_rebalances
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns empty list
- [ ] No error thrown

### T8.3 - Get Rebalance (nonexistent)

```
Tool: get_kafka_rebalance
Parameters: { "rebalanceName": "nonexistent-rebalance" }
```

**Expected:**
- [ ] Returns error indicating rebalance not found

### T8.4 - Diagnose Kafka Rebalance (nonexistent)

```
Tool: diagnose_kafka_rebalance
Parameters: { "rebalanceName": "nonexistent-rebalance" }
```

**Expected:**
- [ ] Returns error indicating rebalance not found

---

## Phase 9: Drain Cleaner Tools

> Requires: `--drain-cleaner`

### T9.1 - List Drain Cleaners

```
Tool: list_drain_cleaners
Parameters: {}
```

**Expected:**
- [ ] Returns 1 entry: `strimzi-drain-cleaner` in namespace `strimzi-drain-cleaner`
- [ ] Entry shows ready status
- [ ] *(Only with a Drain Cleaner that sets env via `valueFrom`/`envFrom`; the dev manifests use literal values, so SKIP otherwise)* A setting supplied through `valueFrom` or a matching `envFrom` ConfigMap/Secret shows `unknown (...)` naming the source, not a value

### T9.2 - Get Drain Cleaner

```
Tool: get_drain_cleaner
Parameters: { "drainCleanerName": "strimzi-drain-cleaner" }
```

**Expected:**
- [ ] Namespace: `strimzi-drain-cleaner`
- [ ] Deployment is ready
- [ ] `version` is `1.8.0`
- [ ] Webhook configuration present (`ValidatingWebhookConfiguration`)
- [ ] Environment variables visible: `STRIMZI_DENY_EVICTION`, `STRIMZI_DRAIN_KAFKA`
- [ ] *(Only with `valueFrom`/`envFrom` env, SKIP on the dev manifests)* `STRIMZI_DENY_EVICTION` set through `valueFrom` or a matching `envFrom` source shows `unknown (...)` naming the source; a literal `env` entry wins over `envFrom`

### T9.3 - Check Drain Cleaner Readiness

```
Tool: check_drain_cleaner_readiness
Parameters: {}
```

> Requires the sensitive RBAC prerequisite in `strimzi-drain-cleaner` (the TLS check reads the `strimzi-drain-cleaner` Secret).

**Expected:**
- [ ] Deployment: healthy
- [ ] Webhook: configured
- [ ] Certificates: valid (`certificate_valid` true, no `unverified_checks`)
- [ ] The `TLS certificate` check detail matches `certificate_days_until_expiry` (n): `Certificate valid, expires in <n> days.` when n > 30, `Certificate valid but expires in <n> days; renew it soon.` when n is 30 or less (the check still passes)
- [ ] Overall verdict: ready
- [ ] *(Only without the sensitive Role bound)* See T9.3b
- [ ] *(Only with `valueFrom`/`envFrom` env, SKIP on the dev manifests)* When `STRIMZI_DENY_EVICTION` comes from `valueFrom` or a matching `envFrom` source, the Operating mode check fails with a recommendation naming the source; the `envFrom` case also notes that an unset variable means the default (standard mode)

### T9.3b - Check Drain Cleaner Readiness without the sensitive Role (manual)

```
Tool: check_drain_cleaner_readiness
Parameters: {}
```

> Manual: remove the sensitive RoleBinding in `strimzi-drain-cleaner` first
> (`kubectl -n strimzi-drain-cleaner delete rolebinding streamshub-mcp-strimzi-sensitive`), and re-grant it afterwards
> (`kubectl apply -n strimzi-drain-cleaner -f install/strimzi-mcp/optional/rolebinding-sensitive.yaml`; no redeploy is needed). Reading the Drain Cleaner TLS Secret now returns `403 Forbidden`.

**Expected:**
- [ ] `certificate_valid` is omitted and the `TLS certificate` check has no `passed` value; its detail says the Secret is forbidden and names the optional sensitive RBAC Role
- [ ] `unverified_checks` is `["TLS certificate"]`
- [ ] Overall verdict: ready (`overall_ready` true) when every other check passes
- [ ] `assess_upgrade_readiness` and `diagnose_kafka_cluster` report the Drain Cleaner TLS check as unverified, not NO-GO, and their progress reads `ready, unverified: TLS certificate`
- [ ] The progress text `ready, unverified: TLS certificate` is only visible in clients that show progress notifications; otherwise mark this check client-limited
- [ ] After re-granting the Role, T9.3 passes again (`certificate_valid` true, no `unverified_checks`)

### T9.4 - Get Drain Cleaner Logs

```
Tool: get_drain_cleaner_logs
Parameters: { "tailLines": 50 }
```

**Expected:**
- [ ] Returns logs from drain cleaner pod(s)
- [ ] Returns the startup lines even when the newest is older than 60 minutes (Drain Cleaner logs mostly at startup; with Loki the unfiltered query reaches back up to `mcp.log.loki.max-lookback`)

### T9.4b - Get Drain Cleaner Logs (filter without time range)

```
Tool: get_drain_cleaner_logs
Parameters: { "filter": "errors", "tailLines": 50 }
```

**Expected:**
- [ ] With the Loki or OpenSearch provider, `warnings` contains a note starting with `Loki searched only the last 60 minutes` or `OpenSearch searched only the last 60 minutes`, so an empty result does not read as an all-clear
- [ ] With the Kubernetes provider, no such note (the filter applies to the last `tailLines` lines)

### T9.5 - Get Events for Drain Cleaner

```
Tool: get_strimzi_events
Parameters: { "resourceName": "strimzi-drain-cleaner", "resourceKind": "DrainCleaner" }
```

**Expected:**
- [ ] Returns events for drain cleaner deployment

---

## Phase 10: KafkaConnect Tools

> Requires: `--connect`

### T10.1 - List Connects

```
Tool: list_kafka_connects
Parameters: {}
```

**Expected:**
- [ ] Returns 1 entry: `mcp-connect` in namespace `strimzi-kafka`
- [ ] Replicas: 1, status: Ready

### T10.2 - Get Connect

```
Tool: get_kafka_connect
Parameters: { "connectName": "mcp-connect" }
```

**Expected:**
- [ ] Name: `mcp-connect`, namespace: `strimzi-kafka`
- [ ] Bootstrap: `mcp-cluster-kafka-bootstrap:9093`
- [ ] Replicas: 1
- [ ] Bootstrap on the TLS port (9093). The response has no authentication/TLS fields; the spec's `authentication.type: tls` is not surfaced
- [ ] OpenShift: build plugins include `camel-timer-source` (v4.18.0). Plain Kubernetes: the dev manifest uses the prebuilt `quay.io/streamshub/mcp-connect-test:latest` image (`spec.image`, no `spec.build`), so the plugin is listed in `connector_plugins` instead
- [ ] Status conditions present
- [ ] OpenShift only (dev manifest uses `spec.build`; on plain Kubernetes the `build` object is absent and the checks below are SKIP, and the dev setup cannot reach the Kubernetes builder-pod case): `build` object present:
  - [ ] `build.output_image` is present and non-empty
  - [ ] `build.output_type` is `docker` or `imagestream`
  - [ ] `build.build_mechanism` is `OpenShiftBuild`
  - [ ] `build.plugins` array contains at least one plugin with `name` and `artifacts`
  - [ ] `build.plugins[0].artifacts` contains at least one artifact with `type` and `source`; `source` is the full Maven URL, unaltered (`https://repo.maven.apache.org/maven2/org/apache/camel/kafkaconnector/...`)
  - [ ] `build.build_logs` is null/absent (dev cluster build is healthy)
  - [ ] `build.builder` is present with `kind=Build` and `phase=Complete` (the Build object persists)
  - [ ] `build.message` indicates build state (e.g., "Build completed" or "Build configured"); it is not an "introspection failed" message
  - [ ] `build.message` never contains a raw API error (no service-account name, no API server address)

### T10.3 - Get Connect Pods

```
Tool: get_kafka_connect_pods
Parameters: { "connectName": "mcp-connect" }
```

**Expected:**
- [ ] Returns exactly 1 pod
- [ ] Pod is Running and Ready

### T10.4 - Get Connect Logs

```
Tool: get_kafka_connect_logs
Parameters: { "connectName": "mcp-connect", "tailLines": 50 }
```

**Expected:**
- [ ] Returns Connect worker logs
- [ ] Should show connector activity. The tail is mostly REST access logs, so confirm with
  `{ "connectName": "mcp-connect", "keywords": ["WorkerSourceTask"], "tailLines": 5 }`, which shows
  `WorkerSourceTask{id=mcp-timer-source-0} Committing offsets ...`

### T10.4a - Get Connect Logs (single container)

```
Tool: get_kafka_connect_logs
Parameters: { "connectName": "mcp-connect", "container": "mcp-connect-connect", "tailLines": 50 }
```

**Expected:**
- [ ] Returns log lines only from the `mcp-connect-connect` container (Strimzi names the container `<connect-name>-connect`)
- [ ] At most 50 lines returned

### T10.5 - Get Events for KafkaConnect

```
Tool: get_strimzi_events
Parameters: { "resourceName": "mcp-connect", "resourceKind": "KafkaConnect", "namespace": "strimzi-kafka" }
```

**Expected:**
- [ ] Returns events for `mcp-connect` including pod events

---

## Phase 11: KafkaConnector Tools

> Requires: `--connect`

### T11.1 - List Connectors

```
Tool: list_kafka_connectors
Parameters: {}
```

**Expected:**
- [ ] Returns at least 1 connector: `mcp-timer-source` in namespace `strimzi-kafka`
- [ ] Each entry has: name, namespace, connect cluster (`mcp-connect`), class, `state` and `readiness` (there is no `status` field)

### T11.2 - List Connectors (by Connect cluster)

```
Tool: list_kafka_connectors
Parameters: { "connectCluster": "mcp-connect" }
```

**Expected:**
- [ ] Returns `mcp-timer-source`
- [ ] All returned connectors belong to `mcp-connect`

### T11.3 - Get Connector

```
Tool: get_kafka_connector
Parameters: { "connectorName": "mcp-timer-source" }
```

**Expected:**
- [ ] Class: `org.apache.camel.kafkaconnector.timersource.CamelTimersourceSourceConnector`
- [ ] Tasks max: 1
- [ ] Config includes: `topics: mcp-connect-timer-topic`, `camel.kamelet.timer-source.period: 60000`
- [ ] Task status: Running
- [ ] `offsets.config_map_name`: `mcp-timer-source-offsets`
- [ ] Non-secret config keys (e.g. `topics`, `camel.kamelet.timer-source.period`) are returned unchanged
- [ ] *(Only when the connector config has secret-named keys, e.g. `*.password`, `*.secret`, `sasl.jaas.config`; the dev connector has none, so SKIP)* their values are `[REDACTED]`. Converter settings such as `key.converter` live in the KafkaConnect `spec.config`, not in the connector

### T11.4 - Get Connector Offsets

The dev connector declares `spec.listOffsets.toConfigMap: mcp-timer-source-offsets`, but the operator only
publishes offsets on request.

> On a re-run the ConfigMap from the previous run still exists, so the "before" step shows `available: true`.
> Delete it first (`kubectl delete configmap mcp-timer-source-offsets -n strimzi-kafka`) or skip the "before" checks.

```
Tool: get_kafka_connector
Parameters: { "connectorName": "mcp-timer-source" }
```

**Expected (before requesting offsets):**
- [ ] `offsets.config_map_name`: `mcp-timer-source-offsets`
- [ ] `offsets.available`: `false`
- [ ] `offsets.message` names the `strimzi.io/connector-offsets` annotation
- [ ] No `offsets.offsets` payload

Then request them and re-run the tool:

```bash
kubectl annotate -n strimzi-kafka kafkaconnector mcp-timer-source strimzi.io/connector-offsets=list
```

**Expected (after the operator writes the ConfigMap):**
- [ ] `offsets.available`: `true`
- [ ] `offsets.offsets` carries an `offsets` array
- [ ] No `offsets.message`

---

## Phase 12: KafkaBridge Tools

> Requires: `--bridge`

### T12.1 - List Bridges

```
Tool: list_kafka_bridges
Parameters: {}
```

**Expected:**
- [ ] Returns 1 entry: `mcp-bridge` in namespace `strimzi-kafka`
- [ ] Replicas: 1

### T12.2 - Get Bridge

```
Tool: get_kafka_bridge
Parameters: { "bridgeName": "mcp-bridge" }
```

**Expected:**
- [ ] Name: `mcp-bridge`, namespace: `strimzi-kafka`
- [ ] Bootstrap: `mcp-cluster-kafka-bootstrap:9093`
- [ ] HTTP port: 8080
- [ ] TLS + client cert authentication configured
- [ ] Replicas: 1

### T12.3 - Get Bridge Pods

```
Tool: get_kafka_bridge_pods
Parameters: { "bridgeName": "mcp-bridge" }
```

**Expected:**
- [ ] Returns exactly 1 pod
- [ ] Pod is Running and Ready

### T12.4 - Get Bridge Logs

```
Tool: get_kafka_bridge_logs
Parameters: { "bridgeName": "mcp-bridge", "tailLines": 50 }
```

**Expected:**
- [ ] Returns bridge pod logs

### T12.4a - Get Bridge Logs (single container)

```
Tool: get_kafka_bridge_logs
Parameters: { "bridgeName": "mcp-bridge", "container": "mcp-bridge-bridge", "tailLines": 50 }
```

**Expected:**
- [ ] Returns log lines only from the `mcp-bridge-bridge` container (Strimzi names the container `<bridge-name>-bridge`)
- [ ] At most 50 lines returned

### T12.5 - Get Events for KafkaBridge

```
Tool: get_strimzi_events
Parameters: { "resourceName": "mcp-bridge", "resourceKind": "KafkaBridge" }
```

**Expected:**
- [ ] Returns events for `mcp-bridge` without a namespace (auto-discovered as `strimzi-kafka`)

### T12.6 - Diagnose Bridge

```
Tool: diagnose_kafka_bridge
Parameters: { "bridgeName": "mcp-bridge" }
```

**Expected:**
- [ ] `bridge.name` is `mcp-bridge`, `bridge.readiness` is `Ready`
- [ ] `pods.pod_summary.total_pods` is 1
- [ ] `steps_completed` contains `bridge_status` and `bridge_pods`
- [ ] Phase 2 areas (`bridge_logs`, `events`, `metrics`) appear in `steps_completed` or `steps_failed`
- [ ] With a Sampling-capable client: `analysis` is present; without one it is omitted
- [ ] `timestamp` and `message` are present

### T12.7 - Diagnose Bridge (not found)

```
Tool: diagnose_kafka_bridge
Parameters: { "bridgeName": "no-such-bridge" }
```

**Expected:**
- [ ] JSON-RPC error `-32002` with `error.data.category` `RESOURCE_NOT_FOUND`
- [ ] Message names `no-such-bridge`, no stack trace

---

## Phase 13: KafkaMirrorMaker2 Tools

> Requires: `--mirror-maker`

### T13.1 - List MirrorMakers

```
Tool: list_kafka_mirror_makers
Parameters: {}
```

**Expected:**
- [ ] Returns 1 entry: `mcp-mirror-maker` in namespace `strimzi-mirror-maker`
- [ ] Replicas: 1
- [ ] `clusters` lists the target `mcp-cluster-mirror` (`mcp-cluster-mirror-kafka-bootstrap.strimzi-kafka-mirror.svc:9092`) first, then the source `mcp-cluster` (`mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9777`, `authentication_type: scram-sha-512`, `tls_enabled: true`)

### T13.2 - Get MirrorMaker

```
Tool: get_kafka_mirror_maker
Parameters: { "mirrorMakerName": "mcp-mirror-maker" }
```

**Expected:**
- [ ] Name: `mcp-mirror-maker`, namespace: `strimzi-mirror-maker`
- [ ] Version: 4.3.1, replicas: 1
- [ ] Source cluster alias: `mcp-cluster` (bootstrap: `mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9777`)
- [ ] Target cluster alias: `mcp-cluster-mirror` (bootstrap: `mcp-cluster-mirror-kafka-bootstrap.strimzi-kafka-mirror.svc:9092`)
- [ ] Topics pattern: `.*`, excludes: `__.*`
- [ ] SCRAM-SHA-512 authentication to source

### T13.3 - Get MirrorMaker Pods

```
Tool: get_kafka_mirror_maker_pods
Parameters: { "mirrorMakerName": "mcp-mirror-maker" }
```

**Expected:**
- [ ] Returns exactly 1 pod
- [ ] Pod is Running and Ready

### T13.4 - Get MirrorMaker Logs

```
Tool: get_kafka_mirror_maker_logs
Parameters: { "mirrorMakerName": "mcp-mirror-maker", "tailLines": 50 }
```

**Expected:**
- [ ] Returns MM2 worker logs
- [ ] Should show replication activity for mirrored topics

### T13.4a - Get MirrorMaker Logs (single container)

```
Tool: get_kafka_mirror_maker_logs
Parameters: { "mirrorMakerName": "mcp-mirror-maker", "container": "mcp-mirror-maker-mirrormaker2", "tailLines": 50 }
```

**Expected:**
- [ ] Returns log lines only from the `mcp-mirror-maker-mirrormaker2` container (Strimzi names the container `<mm2-name>-mirrormaker2`)
- [ ] At most 50 lines returned

### T13.5 - Get Events for MirrorMaker2

```
Tool: get_strimzi_events
Parameters: { "resourceName": "mcp-mirror-maker", "resourceKind": "KafkaMirrorMaker2" }
```

**Expected:**
- [ ] Returns events for `mcp-mirror-maker` without a namespace (auto-discovered as `strimzi-mirror-maker`)

### T13.6 - Get Mirror Cluster Details

```
Tool: get_kafka_cluster
Parameters: { "clusterName": "mcp-cluster-mirror" }
```

**Expected:**
- [ ] Name: `mcp-cluster-mirror`, namespace: `strimzi-kafka-mirror`
- [ ] Version: 4.3.1
- [ ] Only 1 listener: `plain`, bootstrap address `mcp-cluster-mirror-kafka-bootstrap.strimzi-kafka-mirror.svc:9092` (TLS details are in `get_kafka_cluster_config`)
- [ ] No authorization configured (`authorization_enabled: false`)
- [ ] `authentication_enabled: false` and `unauthenticated_listeners` is `["plain"]`
- [ ] `running_kafka_version` present
- [ ] `cluster_id` present and non-empty
- [ ] `reconciliation.up_to_date` is `true`
- [ ] `cluster_security` present: `encryption` `strimzi-tls`, `authentication` `strimzi-mtls` (this is Strimzi's internal inter-component security from `status.clusterSecurity`, not the plain client listener)

### T13.7 - List Mirror Cluster Node Pools

```
Tool: list_kafka_node_pools
Parameters: { "clusterName": "mcp-cluster-mirror" }
```

**Expected:**
- [ ] Returns 1 pool: `mirror-combined`
- [ ] Roles: `[controller, broker]` (combined)
- [ ] Replicas: 1
- [ ] `node_ids` contains exactly 1 integer
- [ ] `status_replicas` is 1
- [ ] `status_roles` contains both `controller` and `broker`
- [ ] `ready` is `true`
- [ ] `reconciliation.up_to_date` is `true`

---

## Phase 14: Metrics Tools

> Metrics require either Prometheus (`--prometheus`) or pod-scraping (default).
> Pod-scraping works without Prometheus but returns point-in-time values only.

### T14.1 - Get Kafka Metrics (default category, then each category)

```
Tool: get_kafka_metrics
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns broker metrics from `mcp-cluster`; without `category` the tool returns the `replication` category only (there is no "all categories" mode)
- [ ] Repeating the call with `"category"` set to `throughput`, `performance` and `resources` returns data for each
- [ ] Each metric has interpretation hints
- [ ] No `message` contains `No samples from`: controller-only pods lack most broker metrics, but they are compared only with other controllers, and every pod returns samples

### T14.2 - Get Kafka Metrics (replication)

```
Tool: get_kafka_metrics
Parameters: { "clusterName": "mcp-cluster", "category": "replication" }
```

**Expected:**
- [ ] Returns replication metrics only
- [ ] Includes: `kafka_controller_kafkacontroller_offlinepartitionscount` (should be 0 on healthy cluster — controller pods now retained after B2a filter fix), `kafka_server_replicamanager_underreplicatedpartitions`, `kafka_server_replicamanager_leadercount`

### T14.3 - Get Kafka Metrics (performance — idle ratio, min aggregation)

The dev Kafka cluster exports metrics with the Strimzi Metrics Reporter (`strimziMetricsReporter` in
`010-Kafka.yaml`). On SMR, `kafka_server_kafkarequesthandlerpool_requesthandleravgidle_percent` is unmapped
by design (`KafkaMetricCategories`), so this test uses the network processor idle ratio instead. Pass
`metricNames` without `category`.

```
Tool: get_kafka_metrics
Parameters: {
  "clusterName": "mcp-cluster",
  "metricNames": "kafka_network_socketserver_networkprocessoravgidle_percent"
}
```

**Expected:**
- [ ] The network processor idle ratio returns data (one value close to 1.0 on an idle dev cluster)
- [ ] At the default level the series carries `aggregation_fn` = `min` (the most saturated broker, not the mean across brokers)
- [ ] Repeating the call with `"aggregation": "BROKER"` returns one series per node pod (brokers and controllers: 9 on the dev cluster), and the default value equals the lowest of them. The metric name is returned as `…avgidlepercent` (the name the backend populates)
- [ ] *(JMX exporter clusters only)* the same checks pass for `kafka_server_kafkarequesthandlerpool_requesthandleravgidle_percent`
- [ ] `{ "clusterName": "mcp-cluster", "category": "performance" }` returns the request metrics (`requestqueuetimems`, `totaltimems`, ... with p50 and p99; on SMR p50 is labelled `quantile: "0.5"`) for `Produce`, `FetchConsumer` and `FetchFollower` only, **and** the network processor idle ratio, and is not truncated. The interpretation carries a `[REQUEST TYPES]` note naming the default
- [ ] Repeating it with `"requestTypes": "*"` returns every request type; `"requestTypes": "Metadata"` returns only `Metadata`

### T14.3b - Get Kafka Metrics (time range)

```
Tool: get_kafka_metrics
Parameters: {
  "clusterName": "mcp-cluster",
  "category": "throughput",
  "rangeMinutes": 30,
  "stepSeconds": 60
}
```

**Expected:**
- [ ] Returns time-series metrics for the last 30 minutes
- [ ] Data points spaced ~60 seconds apart
- [ ] Throughput values present (bytes in/out rates)
- [ ] With the Prometheus provider (the dev default), `message` does not mention an ignored range
- [ ] With the pod-scraping provider (`MCP_METRICS_PROVIDER=streamshub-pod-scraping`), `message` ends with `The pod-scraping metrics provider returns current values only: the requested time range was ignored.`

### T14.4 - Get Kafka Exporter Metrics

```
Tool: get_kafka_exporter_metrics
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns Kafka Exporter metrics (Kafka Exporter is enabled on `mcp-cluster` with `topicRegex: ".*"`)
- [ ] Default category (`consumer_lag`) returns consumer group lag
- [ ] `"category": "partitions"` with `"aggregation": "TOPIC"` returns topic-level stats (the default level for `partitions` is per partition and very large)
- [ ] `"category": "resources"` returns Go process metrics from the Kafka Exporter pod only: `process_cpu_seconds_rate_per_second` (the Prometheus provider converts `process_cpu_seconds_total` to a rate), `process_resident_memory_bytes`, `process_open_fds`, `go_goroutines` (kafka_exporter is a Go binary — no `jvm_*` metrics)

### T14.5 - Get Bridge Metrics

> Requires: `--bridge`

```
Tool: get_kafka_bridge_metrics
Parameters: { "bridgeName": "mcp-bridge" }
```

**Expected:**
- [ ] Returns bridge metrics (Micrometer metrics from the JVM; JMX exporter is NOT used on the Bridge)
- [ ] Resources category returns Micrometer JVM metrics: `jvm_gc_pause_seconds_count`, `jvm_gc_pause_seconds_sum`, `process_cpu_usage`, `jvm_threads_live_threads` (not the JMX-exporter names `jvm_gc_collection_seconds_*` / `jvm_threads_current` / `process_cpu_seconds_total`)

### T14.6 - Get Connect Metrics

> Requires: `--connect`

```
Tool: get_kafka_connect_metrics
Parameters: { "connectName": "mcp-connect" }
```

**Expected:**
- [ ] Returns Connect worker metrics (JMX exporter is configured on `mcp-connect`)
- [ ] Includes connector and task metrics for `mcp-timer-source`

### T14.7 - Get Operator Metrics

```
Tool: get_strimzi_operator_metrics
Parameters: {}
```

**Expected:**
- [ ] Returns Strimzi operator metrics (Micrometer binders; JMX exporter is NOT used on the Operator)
- [ ] Includes: reconciliation counts, durations, managed resource counts
- [ ] JVM category returns Micrometer names: `jvm_gc_pause_seconds_count`, `jvm_gc_pause_seconds_sum`, `process_cpu_usage`, `jvm_threads_live_threads`
- [ ] Resources category includes `strimzi_certificate_expiration_timestamp_ms` (pairing with `get_kafka_cluster_certificates`)

### T14.8 - Get Operator Metrics (specific cluster)

```
Tool: get_strimzi_operator_metrics
Parameters: { "clusterName": "mcp-cluster", "category": "reconciliation" }
```

**Expected:**
- [ ] Returns cluster operator reconciliation metrics (these cover every namespace the operator watches, not only `mcp-cluster`) plus entity operator metrics for `mcp-cluster` (`kind` = `KafkaTopic` / `KafkaUser`)
- [ ] Includes: `strimzi_reconciliations`, `strimzi_reconciliations_failed` (the Prometheus provider returns counters as `<name>_rate_per_second`, e.g. `strimzi_reconciliations_rate_per_second`)
- [ ] Includes: `strimzi_reconciliations_locked` (lock contention), `strimzi_reconciliations_periodical` (timer-triggered), with the same `_rate_per_second` suffix
- [ ] *(Prometheus)* `strimzi_reconciliations_successful_rate_per_second` is above 0 for an operator that reconciled in the last few minutes (the rate window is at least 5 minutes), and the interpretation carries a `[COUNTERS]` note
- [ ] With `"clusterName": "mcp-cluster"` the message names the entity operator only when its series came back; otherwise it says that no entity operator metrics were returned
- [ ] Entity operator series are present (requires the entity-operator PodMonitor to scrape the `healthcheck-to` / `healthcheck-uo` ports)

### T14.9 - Get Cruise Control Metrics

```
Tool: get_cruise_control_metrics
Parameters: { "clusterName": "mcp-cluster", "category": "sampling" }
```

**Expected:**
- [ ] Returns Cruise Control partition monitoring and sample status metrics: `kafka_cruisecontrol_loadmonitor_monitored_partitions_percentage_value`, `kafka_cruisecontrol_loadmonitor_valid_windows_value`, `kafka_cruisecontrol_loadmonitor_total_monitored_windows_value`
- [ ] Sample fetch failure metrics included
- [ ] Category `anomaly` returns balancedness score and goal violation metrics

### T14.10 - Get Metrics (nonexistent cluster)

```
Tool: get_kafka_metrics
Parameters: { "clusterName": "nonexistent-cluster-xyz" }
```

**Expected:**
- [ ] Returns error indicating cluster not found

---

## Phase 15: Diagnostic Tools

### T15.1 - Diagnose Kafka Cluster

```
Tool: diagnose_kafka_cluster
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns multi-section diagnostic report
- [ ] Sections include: cluster status, node pool health (3 pools), pod health (12 pods), operator status
- [ ] Includes: log analysis, event analysis, metrics summary
- [ ] `steps_completed` present (`steps_failed` may be omitted when no step failed)
- [ ] Completes within 120 seconds

### T15.2 - Diagnose Kafka Cluster (with symptom)

```
Tool: diagnose_kafka_cluster
Parameters: {
  "clusterName": "mcp-cluster",
  "symptom": "high latency",
  "sinceMinutes": 60
}
```

**Expected:**
- [ ] With a Sampling-capable client: the triage narrows the gathered areas to latency-related metrics and logs
- [ ] Without Sampling: the symptom is accepted, all areas are gathered and metrics use the `replication` category (for latency metrics use `diagnose_kafka_metrics` with `concern`)
- [ ] Time window matches `sinceMinutes: 60` (metrics range 3600 s, logs and events from the last 60 minutes)

### T15.2b - Diagnose Kafka Storage

```
Tool: diagnose_kafka_storage
Parameters: {
  "clusterName": "mcp-cluster",
  "symptom": "disk pressure"
}
```

**Expected:**
- [ ] Report covers PVCs, storage capacity, volume expansion capability, node pool storage specs, pod health, storage metrics, and events
- [ ] Report completed steps include `cluster_status`, `node_pools`, `pvcs`, `pods`, `storage_metrics`, `events`, and `volume_usage` when every PVC has volume stats
- [ ] `storage_metrics.aggregation` is `broker`: one `kafka_log_log_size` series per broker (summed), not one per topic partition
- [ ] With the Prometheus provider, `volume_usage.volumes` has one entry per PVC with `used_bytes`, `capacity_bytes` and `usage_percent`; compare with `kubectl exec <broker> -- df -h /var/lib/kafka/data-0`
- [ ] With the pod-scraping provider, `volume_usage` has a message that it needs Prometheus and lists every PVC in `missing_pvcs`; `steps_degraded` has `volume_usage: no volume stats for N of N PVCs, ...` and the message ends in `1 steps degraded`
- [ ] `[kind]` With the Prometheus provider but a kubelet that exposes no volume statistics, `volume_usage` lists every PVC in `missing_pvcs`, `steps_degraded` has `volume_usage: no volume stats for N of N PVCs, ...`, and the other steps still complete
- [ ] `steps_failed` is left out when no step failed

### T15.3 - Diagnose Connectivity

```
Tool: diagnose_kafka_connectivity
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Report covers all 4 listeners (plain, tls, console and `route` on `[OpenShift]` / `external` on `[kind]`)
- [ ] Bootstrap servers listed
- [ ] TLS certificates checked for the tls, console and `route`/`external` listeners
- [ ] KafkaUser ACLs reviewed (at least 3 users)
- [ ] Pod health assessed (12 cluster pods: 9 nodes + EO + CC + KE)

### T15.4 - Diagnose Connectivity (specific listener)

```
Tool: diagnose_kafka_connectivity
Parameters: { "clusterName": "mcp-cluster", "listenerName": "tls" }
```

**Expected:**
- [ ] Focuses analysis on the `tls` listener (port 9093, mutual TLS auth)
- [ ] TLS certificate details included
- [ ] `listener_filter` is `tls`
- [ ] `bootstrap_servers` lists only the `tls` listener
- [ ] `users` lists only users with `tls` or `tls-external` authentication
- [ ] Every `cluster_logs` line names `TLS-9093` or `:9093-` (Kubernetes and Loki log providers)
- [ ] With the OpenSearch log provider, `cluster_logs` is not narrowed to the listener and `steps_degraded` has `cluster_logs: not narrowed to listener 'tls', ...`
- [ ] With `"listenerName": "plain"` (no authentication), `users` is empty
- [ ] With `"listenerName": "nosuch"`, the call fails with invalid params and lists `plain, tls, ...`
- [ ] Without the sensitive Role, `certificates` is in `steps_degraded` (not `steps_completed`) and the message counts it as degraded

### T15.5 - Diagnose Kafka Metrics

```
Tool: diagnose_kafka_metrics
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns metrics analysis covering: replication, performance, resources, throughput
- [ ] `replication_metrics` holds the same metrics `get_kafka_metrics` returns for `"category": "replication"` (URP, leader count, partition count, offline replicas, ...)
- [ ] `throughput_metrics` is not empty (on Prometheus its counters are named `*_rate_per_second`)
- [ ] No category is `truncated`, and a truncated category would not flag the others
- [ ] Thresholds and interpretation present
- [ ] For a healthy dev cluster, no critical anomalies expected

### T15.6 - Diagnose Operator Metrics

```
Tool: diagnose_operator_metrics
Parameters: {}
```

**Expected:**
- [ ] Returns operator health report
- [ ] Covers: reconciliation success rate, duration, JVM health
- [ ] Operator logs analyzed for errors

### T15.7 - Diagnose Topic

```
Tool: diagnose_kafka_topic
Parameters: { "topicName": "mcp-test-topic" }
```

> Requires: `--test-clients`

**Expected:**
- [ ] Returns topic diagnostic for `mcp-test-topic`
- [ ] Topic CR status, partition config (3 partitions, 3 replicas)
- [ ] Reconciliation status from topic operator
- [ ] With `"symptom": "consumers are lagging"` on a Ready topic and cluster, `steps_completed` still contains operator logs, events, exporter metrics and consumer lag
- [ ] `events` lists only the `KafkaTopic` and the Entity Operator pod, not broker pods or PVCs
- [ ] Every `exporter_metrics` series has `topic` = `mcp-test-topic` (in `labels` or `common_labels`); no `__consumer_offsets` series
- [ ] `consumer_lag` has one series per consumer group of `mcp-test-topic`, aggregation `topic`, over 15 minutes (with pod scraping, one point-in-time sample per group)

### T15.8 - Diagnose KafkaConnect

> Requires: `--connect`

```
Tool: diagnose_kafka_connect
Parameters: { "connectName": "mcp-connect" }
```

**Expected:**
- [ ] Returns Connect cluster diagnostic
- [ ] Covers: `mcp-connect` status, `mcp-timer-source` connector inventory
- [ ] Pod health (1 pod), logs analyzed

### T15.9 - Diagnose KafkaConnector

> Requires: `--connect`

```
Tool: diagnose_kafka_connector
Parameters: { "connectorName": "mcp-timer-source" }
```

**Expected:**
- [ ] Returns connector-level diagnostic for `mcp-timer-source`
- [ ] Covers: connector status (Camel Timer Source), task status (1 task)
- [ ] Parent cluster `mcp-connect` health checked

### T15.10 - Diagnose MirrorMaker2

> Requires: `--mirror-maker`

```
Tool: diagnose_kafka_mirror_maker
Parameters: { "mirrorMakerName": "mcp-mirror-maker" }
```

**Expected:**
- [ ] Returns MM2 diagnostic report
- [ ] Covers: `mcp-mirror-maker` status, connector health
- [ ] Source (mcp-cluster) and target (mcp-cluster-mirror) connectivity

### T15.11 - Compare Clusters (main vs mirror)

> Requires: `--mirror-maker`

```
Tool: compare_kafka_clusters
Parameters: {
  "clusterName1": "mcp-cluster",
  "namespace1": "strimzi-kafka",
  "clusterName2": "mcp-cluster-mirror",
  "namespace2": "strimzi-kafka-mirror"
}
```

**Expected:**
- [ ] Returns both cluster configs side by side, showing the differences:
  - `mcp-cluster`: 6 brokers + 3 controllers, 4 listeners, TLS, authorization, RF=3
  - `mcp-cluster-mirror`: 1 combined node, 1 listener (plain), no auth, RF=1
- [ ] Listener configuration differences visible in the data
- [ ] Replication factor / min ISR values visible (3 / 2 vs 1 / 1)
- [ ] With a Sampling-capable client: `analysis` highlights the significant differences (there is no server-side diff without Sampling)

### T15.12 - Assess Upgrade Readiness

```
Tool: assess_upgrade_readiness
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns upgrade readiness report
- [ ] Checks: cluster health, replication, operator readiness (RF=3 / min ISR=2 topics are checked inside `preflight_checks`, which reports nothing when they are fine: expect no `topic_durability` finding for them)
- [ ] The replication check gathers metrics over the last 15 minutes (`rangeMinutes=15`) so lag is judged as a trend; without Prometheus the pod-scraping provider returns a single point instead
- [ ] Checks: certificate validity (requires the sensitive RBAC prerequisite)
- [ ] If `--drain-cleaner`: Drain Cleaner status included
- [ ] With a Sampling-capable client: GO / NO-GO verdict present in `analysis`; without Sampling the raw data and `preflight_findings` are returned and there is no verdict
- [ ] `certificates` and `drain_cleaner` are in `steps_completed` (or `steps_failed`), even when the cluster is Ready
- [ ] `preflight_checks` is in `steps_completed` (or `steps_failed`); a fully successful run completes 11 steps
- [ ] With `"targetVersion": "Kafka 9.9.9"` a `preflight_findings` entry with severity `BLOCKER` and check `version_path` reports the version as unsupported by the operator
- [ ] *(Optional, changes the cluster)* A topic with `min.insync.replicas` equal to its replica count (create one with `min.insync.replicas=3`, `replicas=3`, delete it afterwards) yields a `BLOCKER` `topic_durability` finding naming that topic

### T15.12b - Audit Kafka Security

```
Tool: audit_kafka_security
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected:**
- [ ] Returns security audit report
- [ ] Report includes: `cluster` (listeners, authentication, `unauthenticated_listeners: ["plain"]`), `authorization_type`, `certificates` (CA and client cert expiry), `users` (KafkaUser inventory)
- [ ] Report includes: `acl_matrices`, one per resource type that has at least one ACL (topic, group and cluster on the dev cluster; transactionalId only if such ACLs exist), with `broad_grants` flagged (wildcard resource, `All` operation, cluster-level access: on the dev cluster `mm2-user`'s `Alter`/`Create`/`Describe` on the cluster is flagged)
- [ ] `certificates` lists the cluster and clients CA (requires the sensitive RBAC prerequisite)
- [ ] `steps_completed` includes: `cluster_security`, `certificates`, `users`, `acls`
- [ ] If Sampling supported: `analysis` contains structured findings (HIGH/MEDIUM/INFORMATIONAL) and recommendations
- [ ] If Sampling not supported: `analysis` is absent, raw data returned
- [ ] If no KafkaUsers: ACL audit skipped, report still completes with `users: []`
- [ ] `message` and `timestamp` present

### T15.13 - Diagnose Cluster (nonexistent)

```
Tool: diagnose_kafka_cluster
Parameters: { "clusterName": "nonexistent-cluster-xyz" }
```

**Expected:**
- [ ] Returns error or report indicating cluster not found
- [ ] Does not hang or timeout

### T15.14 - Stateless Client MRTR - Diagnose Cluster

> **Emulating a stateless client with curl** (when the real client is stateful): POST JSON-RPC to
> `/mcp` with the headers `MCP-Protocol-Version: 2026-07-28`, `Mcp-Method: tools/call` and `Mcp-Name: <tool name>`, and a
> `_meta` object in `params` with `io.modelcontextprotocol/protocolVersion`, `io.modelcontextprotocol/clientInfo` and
> `io.modelcontextprotocol/clientCapabilities` (`sampling`, and `elicitation` for T15.15). A missing header or `_meta`
> field is reported with an error that names it. To answer an `input_required` result, repeat the call with the returned
> `requestState` and an `inputResponses` entry for each request (`analysis` for sampling). In T15.15 the elicitation answer
> is followed by the sampling request in a second round trip: elicitation first, then sampling.

> **Note:** This test requires a stateless MCP client (streamable HTTP, protocol `2026-07-28`) **that advertises
> Sampling**. A stateless client without Sampling gets the full raw report with no
> `input_required`; record SKIP in that case.

```
Tool: diagnose_kafka_cluster
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected (first call):**
- [ ] Returns `input_required` response requesting LLM analysis sampling
- [ ] Includes system prompt and data payload for analysis
- [ ] Includes `requestState` with resolved namespace

**Expected (retry with sampling result):**
- [ ] Returns full diagnostic report with LLM root cause analysis
- [ ] Analysis section populated (not "N/A")
- [ ] Triage section is skipped (stateless clients do not receive triage)

### T15.15 - Stateless Client MRTR - Namespace Disambiguation

> **Note:** This test requires a stateless MCP client and two clusters with the same name in different namespaces (e.g., deploy a second `mcp-cluster` in a separate namespace).

```
Tool: diagnose_kafka_cluster
Parameters: { "clusterName": "mcp-cluster" }
```

**Expected (first call):**
- [ ] Returns `input_required` response requesting namespace selection
- [ ] Lists candidate namespaces (at least 2)
- [ ] Includes elicitation prompt describing the ambiguity

**Expected (retry with namespace selection):**
- [ ] Proceeds to gather data from the selected namespace
- [ ] May return another `input_required` for analysis sampling
- [ ] Final report matches the selected cluster

### T15.16 - Stateless Client MRTR - Compare Clusters (structured error fallback)

> **Note:** This test requires a stateless MCP client. For `compare_kafka_clusters`, namespace ambiguity is handled via structured error (not MRTR elicitation).

```
Tool: compare_kafka_clusters
Parameters: {
  "clusterName1": "mcp-cluster",
  "clusterName2": "mcp-cluster-mirror"
}
```

**Expected (if either cluster name is ambiguous):**
- [ ] Returns structured error with category `AMBIGUOUS`
- [ ] Error data includes candidate namespaces for the ambiguous cluster
- [ ] Client should re-call with explicit `namespace1` and/or `namespace2`

**Expected (after providing explicit namespaces):**
- [ ] Returns `input_required` response requesting analysis sampling (first call)
- [ ] Returns comparison report with LLM analysis (retry with sampling result)

---

## Phase 16: Error Handling and Edge Cases

### T16.1 - Cluster in wrong namespace

```
Tool: get_kafka_cluster
Parameters: { "clusterName": "mcp-cluster", "namespace": "nonexistent-namespace" }
```

**Expected:**
- [ ] Descriptive error (not a stack trace)

### T16.2 - List in empty namespace

```
Tool: list_kafka_clusters
Parameters: { "namespace": "default" }
```

**Expected:**
- [ ] Returns empty list (no Kafka clusters in `default` namespace)
- [ ] No error thrown

### T16.3 - Metrics with very short range

```
Tool: get_kafka_metrics
Parameters: {
  "clusterName": "mcp-cluster",
  "rangeMinutes": 1,
  "stepSeconds": 10
}
```

**Expected:**
- [ ] Returns metrics or appropriate response for a 1-minute range
- [ ] Does not crash

### T16.4 - Large log request (response size guardrail)

```
Tool: get_kafka_cluster_logs
Parameters: { "clusterName": "mcp-cluster", "tailLines": 1000 }
```

**Expected:**
- [ ] Returns within reasonable time
- [ ] Response respects `mcp.guardrail.max-response-bytes` (default 50 KB)
- [ ] In Claude Code, the result is shown inline, not saved to a tool-results file
- [ ] When truncated, `logs` still holds content close to the size limit (whole log lines, not a ~100-character stub), and the response says it was truncated
- [ ] A truncated response has `truncated: true` at the root, `has_more: true`, `log_lines` equal to the number of log lines in `logs`, and every pod's `=== Pod: <name> ===` header is present
- [ ] Asking for more lines never returns less log content than asking for fewer (compare `tailLines` 100, 200 and 1000 by the number of non-blank lines in `logs`, not by bytes: the size stays flat once the guardrail truncates)
- [ ] Sensitive data is redacted if `mcp.guardrail.log-redaction.enabled` is true
- [ ] Values stored under secret-named JSON fields or config keys are redacted even when the value has no `key=value` shape
- [ ] Container image references are not altered: the digest (`sha256:...`) **and** the image name before it are kept (this needs a pod that runs an image pinned by digest, such as the OpenShift-built Connect image on `[OpenShift]`; on `[kind]` the check is SKIP unless you pin an image by digest yourself)
- [ ] Log messages containing `@` (e.g. Java `Object@1a2b3c`) keep their text

### T16.5 - Over-length log filter (ignored with a warning)

```
Tool: get_kafka_cluster_logs
Parameters: { "clusterName": "mcp-cluster", "filter": "<the letter a repeated 250 times>", "tailLines": 20, "sinceMinutes": 60 }
```

**Expected:**
- [ ] Success, not an error; `logs` holds unfiltered lines (the same lines as without `filter`)
- [ ] `warnings` contains `Filter ignored: the filter is 250 characters long, the maximum is 200; logs are unfiltered.`
- [ ] With the Loki provider, the filter is not sent to Loki (no `Bad Request`)

### T16.6 - Log filter with syntax RE2 does not support

```
Tool: get_kafka_cluster_logs
Parameters: { "clusterName": "mcp-cluster", "filter": "(INFO)\\1", "tailLines": 20, "sinceMinutes": 60 }
```

(The JSON value is `(INFO)\\1`, which is the regex `(INFO)\1`, a backreference.)

**Expected:**
- [ ] `[OpenShift]` `[kind]` with the Loki provider (both environments' default): a failed tool response `Failed to retrieve logs from all <n> pods (<pod names>): Loki query failed: Bad Request, status code 400: <Loki's parse error>`, no stack trace, the reason given once (not once per pod). Loki rejects the RE2-invalid regex
- [ ] With the Kubernetes log provider (`mcp.log.provider` unset): success with unfiltered lines and a `warnings` entry that starts with `Filter ignored: the filter is not a valid RE2 regular expression`
- [ ] A lookbehind such as `(?<=a)b` behaves the same way
- [ ] With the Kubernetes log provider, the filter `(?:.{0,400}){0,400}x` returns promptly with unfiltered lines and a `warnings` entry that starts with `Filter ignored: the filter is too complex`

### T16.7 - Loki rejects a query: backend reason, reported once

```
Tool: get_kafka_cluster_logs
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka", "tailLines": 5000, "sinceMinutes": 60 }
```

**Expected:**
- [ ] `[OpenShift]` `[kind]` with the Loki provider: a failed tool response that starts `Failed to retrieve logs from all <n> pods (<pod names>): Loki query failed: Bad Request, status code 400: ` followed by Loki's reason, such as `max entries limit per query exceeded ...` (Loki's default `max_entries_limit_per_query` is 5000; SKIP if the Loki instance raised it)
- [ ] The Loki reason appears once in the message, not once per pod; no stack trace or Java class name
- [ ] With the Kubernetes log provider: success (no Loki limit)

### T16.8 - Metrics range above 11,000 points per series

```
Tool: get_kafka_metrics
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka", "category": "resources", "rangeMinutes": 10080, "stepSeconds": 1 }
```

**Expected:**
- [ ] JSON-RPC error `-32602`, `error.data.category` `INVALID_PARAMS`, message `stepSeconds=1 gives 604800 points per series over a 10080-minute range; Prometheus allows at most 11000. Use stepSeconds of at least 55, or a shorter range.`
- [ ] Same with any metrics provider (the check runs before the provider)
- [ ] Same call with `"stepSeconds": 55` succeeds; with `"stepSeconds": 0` fails with `stepSeconds must be a positive integer, got: 0`
- [ ] `diagnose_kafka_metrics { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka", "rangeMinutes": 10080, "stepSeconds": 1 }` succeeds and lists every metric category step in `steps_failed` with that message as the reason

### T16.9 - Very large sinceMinutes

```
Tool: get_kafka_cluster_logs
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka", "sinceMinutes": 40000000, "tailLines": 5 }
```

**Expected:**
- [ ] With the Kubernetes log provider: success with the newest lines (40,000,000 minutes overflowed `int` seconds and became a negative window before; it is now capped at about 68 years)
- [ ] `[OpenShift]` `[kind]` with the Loki provider: a failed tool response whose reason is Loki's time-range limit message (such as `the query time range exceeds the limit ...`, see the Loki 400 troubleshooting), not a negative-window error

### T16.10 - Provider name that matches no provider

Setup (restore afterwards with the original values, `streamshub-loki` and `streamshub-prometheus` on the dev deployment):

```
kubectl -n streamshub-mcp set env deploy/streamshub-mcp-strimzi MCP_LOG_PROVIDER=streamshub-lokki MCP_METRICS_PROVIDER=streamshub-prometheuss
kubectl -n streamshub-mcp rollout status deploy/streamshub-mcp-strimzi --timeout=300s
kubectl -n streamshub-mcp logs deploy/streamshub-mcp-strimzi | grep -E "No (log|metrics) provider"
```

```
Tool: get_kafka_cluster_logs
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka", "tailLines": 5 }
Tool: get_kafka_metrics
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka" }
```

**Expected:**
- [ ] The server becomes Ready; its log has two ERROR lines at startup, before any tool call: `No log provider matches mcp.log.provider='streamshub-lokki'. Set it to one of the bundled providers: streamshub-kubernetes, streamshub-loki, streamshub-opensearch. Log tools fail until this is fixed.` and the metrics one naming `streamshub-pod-scraping, streamshub-prometheus`
- [ ] `get_kafka_cluster_logs` is a failed tool response with exactly the log message above (once, no pod names, no class names)
- [ ] `get_kafka_metrics` is a failed tool response starting with `No metrics provider configured: no provider matches mcp.metrics.provider='streamshub-prometheuss'`
- [ ] `list_kafka_clusters` still works

### T16.11 - Kubernetes log provider and a past endTime

Setup: `kubectl -n streamshub-mcp set env deploy/streamshub-mcp-strimzi MCP_LOG_PROVIDER=streamshub-kubernetes` and wait for the rollout; restore `MCP_LOG_PROVIDER=streamshub-loki` afterwards.

```
Tool: get_kafka_cluster_logs
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka", "startTime": "<now - 2h, ISO 8601>", "endTime": "<now - 1h, ISO 8601>", "tailLines": 5 }
```

**Expected:**
- [ ] `warnings` holds one entry starting with `The Kubernetes log provider cannot stop at endTime <endTime>`
- [ ] With `endTime` in the future, or with the Loki provider, there is no such entry

### T16.12 - Metrics from a pod that cannot be scraped

Covered by unit tests (`MetricsQueryServiceTest`, `KafkaMetricsServiceTest`); a live check needs one broker of `mcp-cluster`
to stop answering on its metrics port, which the dev environment does not set up. When it can be arranged (for example a
NetworkPolicy that denies ingress to the metrics port of one `broker-np1` pod on a CNI that enforces it, pod-scraping
provider):

```
Tool: get_kafka_metrics
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka", "category": "throughput" }
```

**Expected:**
- [ ] `message` contains `No samples from 1 of <n> pods (strimzi-kafka/<that pod>)`, and the time series cover the other brokers

### T16.13 - Resource watch recovers after its reconnect attempts run out

Covered by unit tests (`ResourceSubscriptionManagerTest`). A live check needs the server to lose the API server for longer
than the reconnect backoff, which the dev environment does not set up. When it can be arranged (both environments; on kind
the CNI must enforce NetworkPolicies, on OpenShift it does), enable watches with short timings and block egress:

```
kubectl -n streamshub-mcp set env deploy/streamshub-mcp-strimzi MCP_RESOURCE_WATCHES_ENABLED=true \
  MCP_WATCH_RECONNECT_MAX_ATTEMPTS=2 MCP_WATCH_RECONNECT_MAX_DELAY_MS=2000 MCP_WATCH_RECONCILE_INTERVAL=1m
kubectl -n streamshub-mcp rollout status deploy/streamshub-mcp-strimzi --timeout=300s
# deny all egress of the server pod for about 2 minutes, then delete the policy
```

**Expected:**
- [ ] While egress is denied, the log shows `watch reconnection failed after 2 attempts; retrying at the next reconciliation` and the pod becomes NotReady
- [ ] Within one reconcile interval after the policy is deleted, the log shows `watch restarted after exhausting its reconnect attempts` and the pod is Ready again without a restart
- [ ] Restore: remove the four env vars (`MCP_...-`) and wait for the rollout

### T16.14 - Resources are redacted and cached privately

Both environments. Use an MCP client that can read resources (MCP Inspector, or raw JSON-RPC `resources/read`).

```
resources/read  uri: strimzi://kafka.strimzi.io/namespaces/strimzi-kafka/kafkas/mcp-cluster/status
resources/read  uri: strimzi://kafka.strimzi.io/namespaces/strimzi-kafka/kafkatopics/<a topic of mcp-cluster>/status
resources/templates/list
```

**Expected:**
- [ ] Both reads return one JSON text content whose `name` matches the URI; no `[REDACTED]` is expected on the dev resources, and no secret value appears
- [ ] Each `resources/read` result carries `"cacheScope": "private"` and `"ttlMs": 30000` (raw JSON-RPC)
- [ ] `resources/templates/list` returns 6 templates

### T16.15 - ServiceAccount token over plain http

kind only (the dev Prometheus there is `http://prometheus-operated.monitoring.svc:9090` without authentication, which ignores the header; on OpenShift the dev Prometheus URL is `https`, so no warning is expected there).

```
kubectl -n streamshub-mcp set env deploy/streamshub-mcp-strimzi MCP_METRICS_PROMETHEUS_AUTH_MODE=sa-token
kubectl -n streamshub-mcp rollout status deploy/streamshub-mcp-strimzi --timeout=300s
Tool: get_kafka_metrics
Parameters: { "clusterName": "mcp-cluster", "namespace": "strimzi-kafka", "category": "replication" }   (call it twice)
kubectl -n streamshub-mcp logs deploy/streamshub-mcp-strimzi | grep "sends the server's ServiceAccount token"
```

**Expected:**
- [ ] Both calls succeed
- [ ] The log has exactly one WARN: `Prometheus auth-mode=sa-token sends the server's ServiceAccount token over plain http to prometheus-operated.monitoring.svc:9090; use an https URL so the token is not readable on the network`
- [ ] Restore: `kubectl -n streamshub-mcp set env deploy/streamshub-mcp-strimzi MCP_METRICS_PROMETHEUS_AUTH_MODE-` and wait for the rollout

---

## Phase 17: End-to-End Scenarios

These scenarios test realistic workflows. The agent should execute each step
sequentially and verify cross-tool consistency.

### E2E-1: Cluster Health Check

1. `get_kafka_fleet_overview` - note `mcp-cluster` status and broker count
2. `get_strimzi_kafka_cluster_overview` for `mcp-cluster` - note component counts
3. `get_kafka_cluster` for `mcp-cluster` - verify status matches fleet overview
4. `get_kafka_cluster_pods` for `mcp-cluster` - verify 12 pods (3+3+3 nodes + EO + CC + KE)
5. `list_kafka_node_pools` for `mcp-cluster` - verify 3 pools, node replicas sum to 9

**Expected:**
- [ ] Cluster status is consistent across fleet overview, cluster overview, and cluster detail
- [ ] Pod count (12) = controller-np (3) + broker-np1 (3) + broker-np2 (3) + Entity Operator (1) + Cruise Control (1) + Kafka Exporter (1)
- [ ] No contradictory information between tools

### E2E-2: Topic Investigation

1. `list_kafka_topics` for `mcp-cluster` - find `mcp-test-topic`
2. `get_kafka_topic` for `mcp-test-topic` - verify 3 partitions, 3 replicas
3. `get_strimzi_events` for `mcp-cluster` (kind: Kafka) - check for events
4. `diagnose_kafka_topic` for `mcp-test-topic` - verify diagnostic references same data

**Expected:**
- [ ] Topic details consistent between list and get
- [ ] Diagnostic references correct topic config
- [ ] Events (if any) correlate with cluster status

### E2E-3: Connectivity Troubleshooting

1. `get_kafka_cluster` for `mcp-cluster` - note 4 listeners
2. `get_kafka_bootstrap_servers` for `mcp-cluster` - note 4 addresses
3. `get_kafka_cluster_certificates` for `mcp-cluster` - note CA expiry and listener authentication (requires the sensitive RBAC prerequisite)
4. `list_kafka_users` for `mcp-cluster` - note auth types (SCRAM + TLS users)
5. `diagnose_kafka_connectivity` for `mcp-cluster` - verify all above data referenced

**Expected:**
- [ ] Bootstrap addresses match listener config (4 listeners, 4 bootstrap entries)
- [ ] Cluster CA and clients CA certificates present; `listener_authentication` shows `tls`, `console` and `route` (`[OpenShift]`) / `external` (`[kind]`) with TLS enabled, and `plain` with `authentication_type` `none`
- [ ] Diagnostic references listeners, certs, and users

### E2E-4: Operator Health

1. `list_strimzi_operators` - find `strimzi-cluster-operator` in `strimzi` namespace
2. `get_strimzi_operator` for `strimzi-cluster-operator`
3. `get_strimzi_operator_logs` with `sinceMinutes: 30` - check for errors
4. `get_strimzi_operator_metrics` - check reconciliation stats
5. `diagnose_operator_metrics` - verify comprehensive analysis

**Expected:**
- [ ] Operator is healthy and reconciling
- [ ] Reconciliation metrics show activity for `mcp-cluster`
- [ ] Diagnostic covers all aspects

### E2E-5: KafkaConnect Pipeline

> Requires: `--connect`

1. `list_kafka_connects` - find `mcp-connect` in `strimzi-kafka`
2. `get_kafka_connect` for `mcp-connect` - verify 1 replica and the bootstrap address on the TLS port 9093 (the response has no authentication field)
3. `get_kafka_connect_pods` for `mcp-connect` - verify 1 pod Running
4. `list_kafka_connectors` for `mcp-connect` - find `mcp-timer-source`
5. `get_kafka_connector` for `mcp-timer-source` - verify Camel Timer Source, 1 task Running
6. `diagnose_kafka_connect` for `mcp-connect` - comprehensive check

**Expected:**
- [ ] Connect cluster is Ready with 1 pod
- [ ] `mcp-timer-source` is Running with 1 task
- [ ] Connector belongs to `mcp-connect`
- [ ] Diagnostic covers cluster + connector health

### E2E-6: Upgrade Readiness Assessment

1. `get_kafka_cluster` for `mcp-cluster` - note version 4.3.1
2. `get_kafka_cluster_pods` for `mcp-cluster` - verify all 12 pods healthy
3. `get_kafka_metrics` with category `replication` - verify 0 offline partitions
4. If `--drain-cleaner`: `check_drain_cleaner_readiness` - verify ready (without the sensitive Role the TLS check is listed in `unverified_checks` and does not fail `overall_ready`)
5. `get_kafka_cluster_certificates` for `mcp-cluster` - verify certs not expired (requires the sensitive RBAC prerequisite)
6. `assess_upgrade_readiness` for `mcp-cluster` - comprehensive assessment

**Expected:**
- [ ] All individual checks pass on a healthy dev cluster
- [ ] With a Sampling-capable client: assessment gives a GO verdict; without Sampling: `preflight_findings` is absent when there are no findings (and has no `BLOCKER` entry otherwise) and no failed checks in the raw data
- [ ] All data points from individual tools are referenced in assessment
- [ ] `steps_degraded` is absent on the healthy cluster (it appears only when `node_pools_and_pods` gathered just one of its two halves)

### E2E-7: Cross-Cluster Comparison (main vs mirror)

> Requires: `--mirror-maker`

1. `get_kafka_cluster` for `mcp-cluster` - note: 4 listeners, auth, RF=3
2. `get_kafka_cluster` for `mcp-cluster-mirror` - note: 1 listener, no auth, RF=1
3. `get_kafka_cluster_config` for `mcp-cluster` - effective config
4. `get_kafka_cluster_config` for `mcp-cluster-mirror` - effective config
5. `compare_kafka_clusters` - verify differences match

**Expected:**
- [ ] The configs returned by `compare_kafka_clusters` match `get_kafka_cluster_config` for both clusters
- [ ] Config differences (replication.factor, min.insync.replicas, listeners) are visible in the data; with a Sampling-capable client, `analysis` highlights and flags them all
- [ ] No false equivalences reported

---

## Phase 18: Namespace-Scoped RBAC (App Developer)

**Requires:** Two Kafka clusters in different namespaces, MCP deployed with namespace-scoped RoleBindings (not ClusterRoleBinding).

**System test class:** `NamespaceScopedRbacST`

**Setup:** MCP has RoleBinding access only to `strimzi-kafka` and `strimzi` namespaces. A second cluster exists in `strimzi-kafka-2` (inaccessible). `NamespaceScopedRbacST` binds the ClusterRole `streamshub-mcp-strimzi` with RoleBindings in `strimzi-kafka` and `strimzi` instead of the ClusterRoleBinding, with no monitoring binding and no sensitive Role (T18.14 adds it). To run it by hand, delete the ClusterRoleBinding `streamshub-mcp-strimzi`, create those two RoleBindings, and restore the ClusterRoleBinding afterwards.

This phase tests all three server-side error handling patterns under RBAC restriction:
1. **Direct tools** — 403 propagated as a failed tool response
2. **Fleet overview** — graceful degradation
3. **Diagnostic tools** — partial access

> **Note (structured errors, #229):** RBAC/403 failures remain **failed tool responses** (`isError=true`) —
> `KubernetesResourceService` wraps them with a contextual message ("Failed to query/get … (403 Forbidden)"),
> which several tools rely on for graceful degradation, so they are not JSON-RPC protocol errors.
> By contrast, resource-not-found is now a JSON-RPC error (code `-32002`, `error.data.category = "RESOURCE_NOT_FOUND"`),
> invalid-params is `-32602` (`INVALID_PARAMS`), and ambiguity is `-32602` (`AMBIGUOUS`, with
> `error.data.candidates` listing the namespaces). Rate-limit and cancellation also remain failed tool responses.

### T18.1 — list_kafka_clusters (accessible namespace)
- **Tool:** `list_kafka_clusters`
- **Args:** `namespace: strimzi-kafka`
- **Expected:** Returns `mcp-cluster`, no error

### T18.2 — list_kafka_clusters (inaccessible namespace)
- **Tool:** `list_kafka_clusters`
- **Args:** `namespace: strimzi-kafka-2`
- **Expected:** `isError=true`, message contains "403 Forbidden" and ends with `; grant the server's ServiceAccount read access (see the RBAC documentation)`

### T18.3 — list_kafka_clusters (cluster-wide, no namespace)
- **Tool:** `list_kafka_clusters`
- **Args:** _(none)_
- **Expected:** `isError=true` (no cluster-wide list permission)

### T18.4 — get_kafka_cluster (accessible namespace)
- **Tool:** `get_kafka_cluster`
- **Args:** `clusterName: mcp-cluster, namespace: strimzi-kafka`
- **Expected:** Returns cluster, Ready status

### T18.5 — get_kafka_cluster (inaccessible namespace)
- **Tool:** `get_kafka_cluster`
- **Args:** `clusterName: mcp-cluster-2, namespace: strimzi-kafka-2`
- **Expected:** `isError=true`

### T18.6 — get_kafka_cluster (auto-discover, no namespace)
- **Tool:** `get_kafka_cluster`
- **Args:** `clusterName: mcp-cluster`
- **Expected:** `isError=true` (auto-discover uses `.inAnyNamespace()`); the message contains `across all namespaces (403 Forbidden); pass namespace to query one namespace, or grant the server's ServiceAccount read access`

### T18.7 — get_kafka_fleet_overview (accessible namespace)
- **Tool:** `get_kafka_fleet_overview`
- **Args:** `namespace: strimzi-kafka`
- **Expected:** success. `total_clusters=1` only when `strimzi-kafka` holds a single Kafka cluster (more if extra fixtures such as `mcp-cluster-2` exist there); the response lists `namespace_local_resources`, and `mirror_maker_count` is 0 when MirrorMaker 2 runs in a namespace the server cannot read

### T18.8 — get_kafka_fleet_overview (inaccessible namespace)
- **Tool:** `get_kafka_fleet_overview`
- **Args:** `namespace: strimzi-kafka-2`
- **Expected:** `isError=true`

### T18.9 — get_kafka_fleet_overview (cluster-wide, no namespace)
- **Tool:** `get_kafka_fleet_overview`
- **Args:** _(none)_
- **Expected:** `isError=true`

### T18.10 — diagnose_kafka_cluster (accessible namespace)
- **Tool:** `diagnose_kafka_cluster`
- **Args:** `clusterName: mcp-cluster, namespace: strimzi-kafka`
- **Expected:** Success, `steps_completed` non-empty (`cluster_status`, `node_pools`, `pod_health`, `cluster_logs`, `events`, `users`, `metrics`). `steps_failed` is expected to list `drain_cleaner`, `operator_status`, `operator_logs` and `drain_cleaner_logs`, each with a 403 (these lookups are `app=...` queries across all namespaces, which a namespace RoleBinding does not allow). The report has no `drain_cleaner` and no `operator` section: a forbidden lookup is never reported as "not deployed" (`deployed: false`)

### T18.10b — get_strimzi_kafka_cluster_overview (accessible namespace)
- **Tool:** `get_strimzi_kafka_cluster_overview`
- **Args:** `clusterName: mcp-cluster, namespace: strimzi-kafka`
- **Expected:** Success. The cluster summary, `node_pools`, `topics`, `users` and `rebalances` are present. `operator` and `drain_cleaner` are absent, and `warnings` lists `operator: lookup failed: ...` and `drain_cleaner: lookup failed: ...` with a 403 reason (cluster-wide lookups). `kafka_connects`, `kafka_bridges` and `kafka_mirror_makers` are absent with matching warnings whether or not those components are deployed, because their lookups always span all namespaces. No section reports "not deployed" or a `connector_count` of 0 for a failed lookup. On a cluster-wide installation (T1.5) `warnings` is absent

### T18.11 — diagnose_kafka_cluster (inaccessible namespace)
- **Tool:** `diagnose_kafka_cluster`
- **Args:** `clusterName: mcp-cluster-2, namespace: strimzi-kafka-2`
- **Expected:** `isError=true`

### T18.12 — list_drain_cleaners (requires cluster-scope)
- **Tool:** `list_drain_cleaners`
- **Args:** _(none)_
- **Expected:** `isError=true` (ValidatingWebhookConfigurations need cluster-scoped access)

### T18.13 — get_kafka_cluster_certificates (no sensitive RBAC)
- **Tool:** `get_kafka_cluster_certificates`
- **Args:** `clusterName: mcp-cluster, namespace: strimzi-kafka`
- **Expected:** success (`isError=false`) with `certificates: []` and one 403 entry per CA Secret in `errors` (cluster CA and clients CA), as in the sensitive RBAC prerequisite. The `message` ends with `; 2 certificate Secret(s) could not be read (see errors)`

### T18.14 — get_kafka_cluster_certificates (with sensitive RBAC)
- **Tool:** `get_kafka_cluster_certificates`
- **Args:** Same as T18.13, after deploying sensitive Role+RoleBinding
- **Expected:** Success, `certificates` non-empty, `errors` empty, no private keys

---

## Phase 19: Multi-Cluster Same Namespace (Admin)

**Requires:** Two differently-named Kafka clusters in the same namespace, MCP with ClusterRole.

**System test class:** `MultiClusterST`

**Setup:** `mcp-cluster` and `mcp-cluster-2` both in `strimzi-kafka`, MCP with full cluster-wide access.

### T19.1 — get_kafka_fleet_overview (both clusters)
- **Tool:** `get_kafka_fleet_overview`
- **Expected:** `total_clusters >= 2`, both cluster names listed, `total_brokers` = sum

### T19.2 — list_kafka_clusters (both in same namespace)
- **Tool:** `list_kafka_clusters`
- **Args:** `namespace: strimzi-kafka`
- **Expected:** Array with >= 2 entries, both names present

### T19.3 — get_kafka_cluster (cluster 1)
- **Tool:** `get_kafka_cluster`
- **Args:** `clusterName: mcp-cluster` (add `namespace: strimzi-kafka` if the phase 20 fixture, a second `mcp-cluster` in `strimzi-kafka-2`, also exists; otherwise the call is AMBIGUOUS)
- **Expected:** Correct name, Ready

### T19.4 — get_kafka_cluster (cluster 2)
- **Tool:** `get_kafka_cluster`
- **Args:** `clusterName: mcp-cluster-2`
- **Expected:** Correct name, Ready (`mcp-cluster-2` is unique, so no namespace is needed)

### T19.5 — get_kafka_bootstrap_servers (different per cluster)
- **Tool:** `get_kafka_bootstrap_servers`
- **Expected:** Different bootstrap addresses for each cluster

### T19.6 — list_kafka_node_pools (per cluster)
- **Tool:** `list_kafka_node_pools`
- **Args:** `clusterName: mcp-cluster` (add `namespace: strimzi-kafka` if the phase 20 fixture, a second `mcp-cluster` in `strimzi-kafka-2`, also exists; otherwise the call is AMBIGUOUS, see T20.10)
- **Expected:** Each cluster has its own pools

### T19.7 — get_strimzi_kafka_cluster_overview (per cluster)
- **Tool:** `get_strimzi_kafka_cluster_overview`
- **Expected:** Each returns its own node pools

### T19.8 — compare_kafka_clusters
- **Tool:** `compare_kafka_clusters`
- **Args:** `clusterName1: mcp-cluster, clusterName2: mcp-cluster-2` (add `namespace1: strimzi-kafka` when the phase 20 fixture also exists; otherwise `mcp-cluster` is AMBIGUOUS)
- **Expected:** Side-by-side comparison, success

---

## Phase 20: Cross-Namespace Same-Name Disambiguation (Admin)

**Requires:** Same-named Kafka cluster in two different namespaces, MCP with ClusterRole.

**System test class:** `CrossNamespaceAdminST`

**Setup:** `mcp-cluster` in both `strimzi-kafka` and `strimzi-kafka-2`, MCP with full cluster-wide access.

### T20.1 — get_kafka_cluster (ambiguous, no namespace)
- **Tool:** `get_kafka_cluster`
- **Args:** `clusterName: mcp-cluster`
- **Expected:** JSON-RPC error, code `-32602`, `error.data.category = "AMBIGUOUS"`, `error.data.candidates` lists both namespaces; message contains "Multiple" and both namespace names

### T20.2 — get_kafka_cluster (resolved via namespace 1)
- **Tool:** `get_kafka_cluster`
- **Args:** `clusterName: mcp-cluster, namespace: strimzi-kafka`
- **Expected:** Returns cluster with `namespace: strimzi-kafka`

### T20.3 — get_kafka_cluster (resolved via namespace 2)
- **Tool:** `get_kafka_cluster`
- **Args:** `clusterName: mcp-cluster, namespace: strimzi-kafka-2`
- **Expected:** Returns cluster with `namespace: strimzi-kafka-2`

### T20.4 — get_kafka_fleet_overview (all namespaces)
- **Tool:** `get_kafka_fleet_overview`
- **Expected:** `total_clusters >= 2`

### T20.5 — get_kafka_fleet_overview (per namespace)
- **Tool:** `get_kafka_fleet_overview`
- **Precondition:** run phase 20 in an environment without the phase 19 fixture; with `mcp-cluster-2` also in `strimzi-kafka`, that namespace has 2 clusters.
- **Expected:** Each namespace shows exactly 1 cluster

### T20.6 — list_kafka_clusters (per namespace)
- **Tool:** `list_kafka_clusters`
- **Precondition:** same as T20.5.
- **Expected:** Each namespace returns 1 cluster with correct namespace field

### T20.7 — compare_kafka_clusters (cross-namespace)
- **Tool:** `compare_kafka_clusters`
- **Args:** Same name with `namespace1: strimzi-kafka, namespace2: strimzi-kafka-2`
- **Expected:** Success, side-by-side comparison

### T20.8 — get_kafka_bootstrap_servers (per namespace)
- **Tool:** `get_kafka_bootstrap_servers`
- **Expected:** Different addresses for same-named cluster in different namespaces

### T20.9 — diagnose_kafka_cluster (with namespace)
- **Tool:** `diagnose_kafka_cluster`
- **Args:** `clusterName: mcp-cluster, namespace: strimzi-kafka`
- **Expected:** Success, targets correct cluster

### T20.10 — list tools (ambiguous cluster name, no namespace)
- **Tools:** `list_kafka_node_pools`, `list_kafka_topics`, `list_kafka_users`, `get_kafka_user_acls_matrix` (one call each)
- **Args:** `clusterName: mcp-cluster`
- **Expected:** each fails with `-32602`, `error.data.category = "AMBIGUOUS"`, `error.data.candidates` lists `strimzi-kafka` and `strimzi-kafka-2` (for `list_kafka_topics`, `list_kafka_users` and `get_kafka_user_acls_matrix`: the namespaces that hold the cluster's KafkaTopics/KafkaUsers, the Kafka namespaces when there are none); no merged list is returned. Passing a listed candidate as `namespace` returns that namespace's resources

### T20.11 — list_kafka_node_pools (resolved via namespace)
- **Tool:** `list_kafka_node_pools`
- **Args:** `clusterName: mcp-cluster, namespace: strimzi-kafka-2`
- **Expected:** only the pools of the `strimzi-kafka-2` cluster, every item with `namespace: strimzi-kafka-2`

### T20.12 — list tools (unique cluster name, no namespace)
- **Tool:** `list_kafka_node_pools`
- **Args:** `clusterName: mcp-cluster-2` (needs the phase 19 fixture)
- **Expected:** success without a namespace; unchanged behaviour when only one cluster has the name

### T20.13 — node pool tools (same pool name in both namespaces)
- **Precondition:** create the same-named pool in both namespaces (see the fixture below).
- **Tools:** `get_kafka_node_pool`, `get_kafka_node_pool_pods`, `diagnose_kafka_node_pool`
- **Args:** `clusterName: mcp-cluster, nodePoolName: dup-pool` (no namespace)
- **Expected:** `get_*` fail with `-32602` `AMBIGUOUS` and both namespaces as candidates; `diagnose_kafka_node_pool` asks which namespace to use (elicitation) or returns the same `AMBIGUOUS` error when the client cannot elicit. With `namespace: strimzi-kafka-2` each succeeds for that namespace's pool.
- **Fixture:** `kubectl -n <ns> apply` of a `KafkaNodePool` named `dup-pool` with label `strimzi.io/cluster: mcp-cluster`, `replicas: 1`, `roles: [broker]` and `ephemeral` storage, in both `strimzi-kafka` and `strimzi-kafka-2`; delete both afterwards.

### T20.14 — invalid names
- **Tools:** `get_kafka_node_pool_pods`, `get_kafka_connect_pods`, `get_kafka_connect_logs`, `get_strimzi_operator_pod`
- **Args:** a name or namespace with an underscore (for example `bad_name`); uppercase letters are lowercased first and do not trigger the error
- **Expected:** `-32602`, `error.data.category = "INVALID_PARAMS"`, no Kubernetes call

---

## Test Results Summary Template

| Phase | Test ID | Tool | Requires | Result | Notes |
|-------|---------|------|----------|--------|-------|
| 1     | T1.1    | get_kafka_fleet_overview | core | | |
| 1     | T1.2    | get_kafka_fleet_overview (ns) | core | | |
| 1     | T1.3    | list_kafka_clusters | core | | |
| 1     | T1.4    | list_kafka_clusters (ns) | core | | |
| 1     | T1.5    | get_strimzi_kafka_cluster_overview | core | | |
| 1     | T1.6    | get_strimzi_kafka_cluster_overview (nonexistent) | core | | |
| 2     | T2.1    | get_kafka_cluster | core | | |
| 2     | T2.2    | get_kafka_cluster (ns) | core | | |
| 2     | T2.3    | get_kafka_cluster (nonexistent) | core | | |
| 2     | T2.4    | get_kafka_cluster (wrong ns) | core | | |
| 2     | T2.5    | get_kafka_bootstrap_servers | core | | |
| 2     | T2.6    | get_kafka_cluster_certificates | core | | |
| 2     | T2.7    | get_kafka_cluster_certificates (listener) | core | | |
| 2     | T2.7b   | get_kafka_cluster_policies | core | | |
| 2     | T2.7c   | get_kafka_pvcs | core | | |
| 2     | T2.7d   | get_strimzi_pod_sets | core | | |
| 2     | T2.8    | get_kafka_cluster_pods | core | | |
| 2     | T2.9    | get_kafka_cluster_config | core | | |
| 2     | T2.10   | get_kafka_cluster_logs | core | | |
| 2     | T2.11   | get_kafka_cluster_logs (filter) | core | | |
| 2     | T2.11a  | get_kafka_cluster_logs (errors shortcut, JVM start line) | core | | |
| 2     | T2.12   | get_kafka_cluster_logs (keywords) | core | | |
| 2     | T2.13   | get_kafka_cluster_logs (specific pod) | core | | |
| 2     | T2.14   | get_kafka_cluster_logs (no match) | core | | |
| 2     | T2.15   | get_kafka_cluster_logs (single container) | core | | |
| 3     | T3.1    | list_kafka_topics | core | | |
| 3     | T3.2    | list_kafka_topics (paginated) | core | | |
| 3     | T3.3    | list_kafka_topics (page 2) | core | | |
| 3     | T3.3a   | list_kafka_topics (name filter) | core | | |
| 3     | T3.3b   | list_kafka_topics (status filter) | core | | |
| 3     | T3.3c   | list_kafka_topics (unmanaged filter) | core | | |
| 3     | T3.3d   | list_kafka_topics (nonexistent cluster) | core | | |
| 3     | T3.4    | get_kafka_topic | --test-clients | | |
| 3     | T3.5    | get_kafka_topic (nonexistent) | core | | |
| 3     | T3.5a   | get_kafka_topic (Kafka name, not a Kubernetes name) | --test-clients | | |
| 3     | T3.5b   | get_kafka_topic (wrong cluster) | --test-clients | | |
| 4     | T4.1    | list_kafka_node_pools | core | | |
| 4     | T4.1a   | list_kafka_node_pools (nonexistent cluster) | core | | |
| 4     | T4.2    | get_kafka_node_pool (controller) | core | | |
| 4     | T4.3    | get_kafka_node_pool (broker) | core | | |
| 4     | T4.4    | get_kafka_node_pool_pods | core | | |
| 4     | T4.5    | get_kafka_node_pool (nonexistent) | core | | |
| 4     | T4.6    | diagnose_kafka_node_pool | core | | |
| 4     | T4.7    | diagnose_kafka_node_pool (not found) | core | | |
| 5     | T5.1    | list_kafka_users | core | | |
| 5     | T5.2    | list_kafka_users (cluster) | core | | |
| 5     | T5.2a   | list_kafka_users (nonexistent cluster) | core | | |
| 5     | T5.3    | get_kafka_user (SCRAM+quotas) | core | | |
| 5     | T5.4    | get_kafka_user (TLS) | core | | |
| 5     | T5.5    | get_kafka_user (admin) | core | | |
| 5     | T5.6    | get_kafka_user (nonexistent) | core | | |
| 5     | T5.7    | get_kafka_user_acls_matrix (topics) | core | | |
| 5     | T5.8    | get_kafka_user_acls_matrix (invalid resourceType) | core | | |
| 5     | T5.9    | get_kafka_user_acls_matrix (cluster) | core | | |
| 5     | T5.10   | get_kafka_user_acls_matrix (nonexistent cluster) | core | | |
| 6     | T6.1    | list_strimzi_operators | core | | |
| 6     | T6.2    | get_strimzi_operator | core | | |
| 6     | T6.3    | get_strimzi_operator (ns) | core | | |
| 6     | T6.4    | get_strimzi_operator_logs | core | | |
| 6     | T6.5    | get_strimzi_operator_logs (filter) | core | | |
| 6     | T6.5a   | get_strimzi_operator_logs (container) | core | | |
| 6     | T6.6    | get_strimzi_operator_pod | core | | |
| 6     | T6.7    | get_strimzi_operator_config | core | | |
| 6     | T6.8    | get_strimzi_operator_config (not found) | core | | |
| 7     | T7.1    | get_strimzi_events (Kafka) | core | | |
| 7     | T7.2    | get_strimzi_events (time-scoped) | core | | |
| 7     | T7.3    | get_strimzi_events (Operator) | core | | |
| 7     | T7.4    | get_strimzi_events (nonexistent) | core | | |
| 7     | T7.5    | get_strimzi_events (invalid kind) | core | | |
| 8     | T8.1    | list_kafka_rebalances (empty) | core | | |
| 8     | T8.2    | list_kafka_rebalances (cluster) | core | | |
| 8     | T8.3    | get_kafka_rebalance (nonexistent) | core | | |
| 8     | T8.4    | diagnose_kafka_rebalance (nonexistent) | core | | |
| 9     | T9.1    | list_drain_cleaners | --drain-cleaner | | |
| 9     | T9.2    | get_drain_cleaner | --drain-cleaner | | |
| 9     | T9.3    | check_drain_cleaner_readiness | --drain-cleaner | | |
| 9     | T9.3b   | check_drain_cleaner_readiness (no sensitive Role, manual) | --drain-cleaner | | |
| 9     | T9.4    | get_drain_cleaner_logs | --drain-cleaner | | |
| 9     | T9.4b   | get_drain_cleaner_logs (filter, no time range) | --drain-cleaner | | |
| 9     | T9.5    | get_strimzi_events (DrainCleaner) | --drain-cleaner | | |
| 10    | T10.1   | list_kafka_connects | --connect | | |
| 10    | T10.2   | get_kafka_connect | --connect | | |
| 10    | T10.3   | get_kafka_connect_pods | --connect | | |
| 10    | T10.4   | get_kafka_connect_logs | --connect | | |
| 10    | T10.4a  | get_kafka_connect_logs (container) | --connect | | |
| 10    | T10.5   | get_strimzi_events (KafkaConnect) | --connect | | |
| 11    | T11.1   | list_kafka_connectors | --connect | | |
| 11    | T11.2   | list_kafka_connectors (cluster) | --connect | | |
| 11    | T11.3   | get_kafka_connector | --connect | | |
| 11    | T11.4   | get_kafka_connector (offsets) | --connect | | |
| 12    | T12.1   | list_kafka_bridges | --bridge | | |
| 12    | T12.2   | get_kafka_bridge | --bridge | | |
| 12    | T12.3   | get_kafka_bridge_pods | --bridge | | |
| 12    | T12.4   | get_kafka_bridge_logs | --bridge | | |
| 12    | T12.4a  | get_kafka_bridge_logs (container) | --bridge | | |
| 12    | T12.5   | get_strimzi_events (KafkaBridge) | --bridge | | |
| 12    | T12.6   | diagnose_kafka_bridge | --bridge | | |
| 12    | T12.7   | diagnose_kafka_bridge (not found) | --bridge | | |
| 13    | T13.1   | list_kafka_mirror_makers | --mirror-maker | | |
| 13    | T13.2   | get_kafka_mirror_maker | --mirror-maker | | |
| 13    | T13.3   | get_kafka_mirror_maker_pods | --mirror-maker | | |
| 13    | T13.4   | get_kafka_mirror_maker_logs | --mirror-maker | | |
| 13    | T13.4a  | get_kafka_mirror_maker_logs (container) | --mirror-maker | | |
| 13    | T13.5   | get_strimzi_events (MM2) | --mirror-maker | | |
| 13    | T13.6   | get_kafka_cluster (mirror) | --mirror-maker | | |
| 13    | T13.7   | list_kafka_node_pools (mirror) | --mirror-maker | | |
| 14    | T14.1   | get_kafka_metrics | core | | |
| 14    | T14.2   | get_kafka_metrics (replication) | core | | |
| 14    | T14.3   | get_kafka_metrics (performance, min aggregation) | core | | |
| 14    | T14.3b  | get_kafka_metrics (time range) | core | | |
| 14    | T14.4   | get_kafka_exporter_metrics | core | | |
| 14    | T14.5   | get_kafka_bridge_metrics | --bridge | | |
| 14    | T14.6   | get_kafka_connect_metrics | --connect | | |
| 14    | T14.7   | get_strimzi_operator_metrics | core | | |
| 14    | T14.8   | get_strimzi_operator_metrics (cluster) | core | | |
| 14    | T14.9   | get_cruise_control_metrics | core | | |
| 14    | T14.10  | get_kafka_metrics (nonexistent cluster) | core | | |
| 15    | T15.1   | diagnose_kafka_cluster | core | | |
| 15    | T15.2   | diagnose_kafka_cluster (symptom) | core | | |
| 15    | T15.2b  | diagnose_kafka_storage | core | | |
| 15    | T15.3   | diagnose_kafka_connectivity | core | | |
| 15    | T15.4   | diagnose_kafka_connectivity (listener) | core | | |
| 15    | T15.5   | diagnose_kafka_metrics | core | | |
| 15    | T15.6   | diagnose_operator_metrics | core | | |
| 15    | T15.7   | diagnose_kafka_topic | --test-clients | | |
| 15    | T15.8   | diagnose_kafka_connect | --connect | | |
| 15    | T15.9   | diagnose_kafka_connector | --connect | | |
| 15    | T15.10  | diagnose_kafka_mirror_maker | --mirror-maker | | |
| 15    | T15.11  | compare_kafka_clusters | --mirror-maker | | |
| 15    | T15.12  | assess_upgrade_readiness | core | | |
| 15    | T15.12b | audit_kafka_security | core | | |
| 15    | T15.13  | diagnose_kafka_cluster (nonexistent) | core | | |
| 15    | T15.14  | MRTR: diagnose_kafka_cluster (stateless client) | core, stateless client | | |
| 15    | T15.15  | MRTR: namespace disambiguation (stateless client) | 2 same-name clusters, stateless client | | |
| 15    | T15.16  | MRTR: compare_kafka_clusters (structured error) | --mirror-maker, stateless client | | |
| 16    | T16.1   | error: wrong namespace | core | | |
| 16    | T16.2   | error: empty namespace | core | | |
| 16    | T16.3   | error: short metric range | core | | |
| 16    | T16.4   | perf: large log request | core | | |
| 16    | T16.5   | error: over-length log filter | core | | |
| 16    | T16.6   | error: RE2-invalid log filter | core | | |
| 17    | E2E-1   | Cluster Health Check | core | | |
| 17    | E2E-2   | Topic Investigation | --test-clients | | |
| 17    | E2E-3   | Connectivity Troubleshooting | core | | |
| 17    | E2E-4   | Operator Health | core | | |
| 17    | E2E-5   | KafkaConnect Pipeline | --connect | | |
| 17    | E2E-6   | Upgrade Readiness | core | | |
| 17    | E2E-7   | Cross-Cluster Comparison | --mirror-maker | | |
| 18    | T18.1   | list_kafka_clusters (accessible ns) | rbac-scoped | | |
| 18    | T18.2   | list_kafka_clusters (inaccessible ns) | rbac-scoped | | |
| 18    | T18.3   | list_kafka_clusters (cluster-wide) | rbac-scoped | | |
| 18    | T18.4   | get_kafka_cluster (accessible ns) | rbac-scoped | | |
| 18    | T18.5   | get_kafka_cluster (inaccessible ns) | rbac-scoped | | |
| 18    | T18.6   | get_kafka_cluster (auto-discover) | rbac-scoped | | |
| 18    | T18.7   | get_kafka_fleet_overview (accessible) | rbac-scoped | | |
| 18    | T18.8   | get_kafka_fleet_overview (inaccessible) | rbac-scoped | | |
| 18    | T18.9   | get_kafka_fleet_overview (cluster-wide) | rbac-scoped | | |
| 18    | T18.10  | diagnose_kafka_cluster (accessible) | rbac-scoped | | |
| 18    | T18.10b | get_strimzi_kafka_cluster_overview (accessible) | rbac-scoped | | |
| 18    | T18.11  | diagnose_kafka_cluster (inaccessible) | rbac-scoped | | |
| 18    | T18.12  | list_drain_cleaners (cluster-scope) | rbac-scoped | | |
| 18    | T18.13  | certificates (no sensitive RBAC) | rbac-scoped | | |
| 18    | T18.14  | certificates (with sensitive RBAC) | rbac-scoped | | |
| 19    | T19.1   | fleet overview (both clusters) | multi-cluster | | |
| 19    | T19.2   | list clusters (both in same ns) | multi-cluster | | |
| 19    | T19.3   | get cluster 1 | multi-cluster | | |
| 19    | T19.4   | get cluster 2 | multi-cluster | | |
| 19    | T19.5   | bootstrap servers differ | multi-cluster | | |
| 19    | T19.6   | node pools per cluster | multi-cluster | | |
| 19    | T19.7   | cluster overview per cluster | multi-cluster | | |
| 19    | T19.8   | compare clusters | multi-cluster | | |
| 20    | T20.1   | get cluster (ambiguous) | cross-ns | | |
| 20    | T20.2   | get cluster (resolved ns-1) | cross-ns | | |
| 20    | T20.3   | get cluster (resolved ns-2) | cross-ns | | |
| 20    | T20.4   | fleet overview (all) | cross-ns | | |
| 20    | T20.5   | fleet overview (per ns) | cross-ns | | |
| 20    | T20.6   | list clusters (per ns) | cross-ns | | |
| 20    | T20.7   | compare (cross-ns) | cross-ns | | |
| 20    | T20.8   | bootstrap servers (per ns) | cross-ns | | |
| 20    | T20.9   | diagnose (with ns) | cross-ns | | |
| 20    | T20.10  | list tools (ambiguous) | cross-ns | | |
| 20    | T20.11  | list node pools (resolved ns) | cross-ns | | |
| 20    | T20.12  | list tools (unique name) | cross-ns, multi-cluster | | |
| 20    | T20.13  | node pool tools (duplicate pool) | cross-ns | | |
| 20    | T20.14  | invalid names | core | | |
