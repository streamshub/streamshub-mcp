# MCP Server for Strimzi

A Quarkus application that provides management tools for Apache Kafka clusters deployed by Strimzi via MCP (Model Context Protocol) for AI assistants and automation.

## Overview

The MCP Server for Strimzi enables AI assistants to manage and troubleshoot Strimzi-managed Kafka clusters on Kubernetes.
Ask your AI assistant questions like:

- "List all Kafka clusters"
- "Show me error logs from the last hour"
- "Are there any under-replicated partitions?"
- "Diagnose connectivity issues"

The AI assistant uses MCP tools to interact with your Kubernetes cluster and provide answers.

## Key features

- **Diagnostic tools** -- Multi-step workflows with LLM-guided triage for cluster health, connectivity, metrics, and operator analysis
- **Cluster management** -- List and inspect clusters, topics, node pools, operators, pods, certificates, and bootstrap servers
- **Log collection** -- Automatic error detection with filtering by level, keywords, and time range (Kubernetes API or Grafana Loki)
- **Metrics analysis** -- Category-based queries for replication, throughput, performance, and resources (pod scraping or Prometheus)
- **Security guardrails** -- Log redaction, response size limits, and per-category rate limiting
- **Resource monitoring** -- Real-time Kubernetes watch subscriptions with automatic change notifications

## Quickstart

```bash
kubectl apply -k "https://github.com/streamshub/streamshub-mcp/install/strimzi-mcp/overlays/dev?ref=<release-tag>"   # deploy (tags: releases page)
kubectl -n streamshub-mcp rollout status deploy/streamshub-mcp-strimzi                                               # wait until ready
kubectl -n streamshub-mcp port-forward svc/streamshub-mcp-strimzi 8080:8080                                          # expose locally
claude mcp add --transport http strimzi http://localhost:8080/mcp                                                    # connect a client (Claude Code shown)
```

The server needs Strimzi-managed Kafka resources to inspect; the getting started guide shows how to set up a test cluster
and how to connect other clients.
The guide is built with `./mvnw -N -Pdocs package` (output in `target/documentation/`).

## Documentation

Full documentation lives in the [`documentation/`](../documentation/) directory as modular AsciiDoc.
Build it to HTML with `./mvnw -N -Pdocs package` (output in `target/documentation/`), or read the
[MCP Server for Strimzi guide](../documentation/strimzi-mcp/strimzi-mcp.adoc) source, which covers
getting started, installation, configuration, the tools reference, usage examples, and troubleshooting.

## License

[Apache License 2.0](../LICENSE)
