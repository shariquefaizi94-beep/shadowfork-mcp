# Changelog

## Unreleased

- Command line mode (`--replay`) that compares two services or images without an MCP client, writes a Markdown report,
  the audit bundle and a regression test, and exits with 0, 2 or 1.

## 0.1.0

First release.

- Replays NDJSON or HAR traffic against a baseline and a patched service, in Docker or against two running endpoints.
- Reports differences in responses, outbound calls and latency, with a `VERIFIED` or `REGRESSED` verdict.
- Generates a JUnit 5 regression test and a TraceProof evidence bundle.
- Six MCP tools and two resources, over STDIO or Streamable HTTP.

Needs Java 21. Download the `.jar` to run it yourself, or the `.mcpb` bundle for clients that support it.
