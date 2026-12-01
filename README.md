# StreamsHub MCP

[![Build](https://github.com/streamshub/streamshub-mcp/actions/workflows/build.yml/badge.svg)](https://github.com/streamshub/streamshub-mcp/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/streamshub/streamshub-mcp)](https://github.com/streamshub/streamshub-mcp/releases/latest)
[![License](https://img.shields.io/github/license/streamshub/streamshub-mcp)](LICENSE)
![Java](https://img.shields.io/badge/Java-21%2B-blue)

StreamsHub MCP provides Model Context Protocol (MCP) servers that give AI assistants direct access to Kubernetes-based streaming infrastructure.
Each component of your streaming stack gets its own MCP server that can be deployed independently.

Works with any MCP-compatible client including Claude Code, Claude Desktop, VS Code, Copilot, and more.

## MCP servers

| Server | Description |
|--------|-------------|
| [MCP Server for Strimzi](strimzi-mcp/) | Manage and troubleshoot Strimzi-managed Kafka clusters on Kubernetes |

## Key capabilities

StreamsHub MCP servers leverage the full MCP specification:

- **Prompt templates** -- Structured diagnostic workflows that guide the LLM step-by-step through complex troubleshooting
- **Resource templates** -- Live cluster state exposed as structured context that clients can attach directly to conversations
- **Resource subscriptions** -- Kubernetes watches that push real-time notifications when cluster state changes
- **Completions** -- Dynamic autocomplete for parameters (namespaces, cluster names, topics) powered by live Kubernetes queries
- **Progress and cancellation** -- Long-running operations report progress and support mid-operation cancellation

## Quickstart

```bash
kubectl apply -k "https://github.com/streamshub/streamshub-mcp/install/strimzi-mcp/overlays/dev?ref=<release-tag>"   # deploy (tags: releases page)
kubectl -n streamshub-mcp rollout status deploy/streamshub-mcp-strimzi                                               # wait until ready
kubectl -n streamshub-mcp port-forward svc/streamshub-mcp-strimzi 8080:8080                                          # expose locally
claude mcp add --transport http strimzi http://localhost:8080/mcp                                                    # connect a client (Claude Code shown)
```

The server needs Strimzi-managed Kafka resources to inspect; the getting started guide shows how to set up a test cluster
and how to connect other clients.
Build the guide to HTML with `./mvnw -N -Pdocs package` and open `target/documentation/index.html`.

## Getting started

Pick a server from the table above and follow its getting started guide.
For the full documentation, see the [`documentation/`](documentation/) directory (modular AsciiDoc).
Build it to HTML locally with `./mvnw -N -Pdocs package` (output in `target/documentation/`).

## Development

```bash
./mvnw compile              # Compile all modules (includes checkstyle)
./mvnw test                 # Run unit tests
./mvnw verify -Psystemtest  # Run system tests (requires Kubernetes cluster)
```

For more details:

- [Contributing](CONTRIBUTING.md) -- Contribution workflow and guidelines
- [Testing](dev/docs/TESTING.md) -- Unit and system test guide

## Built with

- [Quarkus](https://quarkus.io/) -- Cloud-native Java framework
- [Fabric8 Kubernetes Client](https://github.com/fabric8io/kubernetes-client) -- Kubernetes API access
- [Quarkus MCP Server](https://docs.quarkiverse.io/quarkus-mcp-server/dev/index.html) -- MCP protocol implementation

## Security

To report a vulnerability, follow the organisation-wide [security policy](https://github.com/streamshub/.github/blob/main/SECURITY.md).

## License

[Apache License 2.0](LICENSE)
