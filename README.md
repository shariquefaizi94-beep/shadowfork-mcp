# ShadowFork MCP

**Your AI patched the microservice. Replay production traffic before it ships.**

[![CI](https://github.com/shariquefaizi94-beep/shadowfork-mcp/actions/workflows/ci.yml/badge.svg)](https://github.com/shariquefaizi94-beep/shadowfork-mcp/actions/workflows/ci.yml)
[![Java 21](https://img.shields.io/badge/Java-21-blue)](https://openjdk.org/projects/jdk/21/)
[![License: MIT](https://img.shields.io/badge/License-MIT-green)](LICENSE)

> AI may propose. Evidence must prove.

ShadowFork is an MCP server that runs the current and the patched version of a service side by side, replays captured
HTTP traffic against both, and reports what changed: responses, latency, and the outbound calls each version made. It
ignores values that differ on every call, such as UUIDs and timestamps. It needs no LLM or API keys.

It is the runtime member of a small family:
[JarProof](https://github.com/shariquefaizi94-beep/jarproof) tests what an AI claims about a legacy JAR,
[MigrateProof](https://github.com/shariquefaizi94-beep/migrateproof) compares an old JAR with an upgraded one, and
[TraceProof](https://github.com/shariquefaizi94-beep/traceproof) checks AI-agent audit logs against a policy.

## Try it in 30 seconds

You need Java 21 and Maven. The demo needs neither Docker nor a network connection.

```bash
git clone https://github.com/shariquefaizi94-beep/shadowfork-mcp && cd shadowfork-mcp
mvn -B package -DskipTests
java -jar target/shadowfork-mcp-0.1.0.jar --demo --strict --spring.main.web-application-type=none
```

The demo replays 20 orders against `orders-v1` and an "AI-patched" `orders-v2` with three planted bugs: a rounding
change, a lost billing webhook and a slow path. Every response also carries a random request ID, a timestamp and a
version string, and none of those are reported. Output of a real run:

```text
ShadowFork MCP 0.1.0 - offline demo
AI may propose. Evidence must prove.

INGEST   20 requests (NDJSON), 29 auth headers stripped, 20 personal fields redacted
FORK     orders-v1 (baseline) and orders-v2 (AI-patched candidate)
REPLAY   20 request pairs, 4 in flight, 172 ms
         baseline  p50   7.0 ms   p95  14.7 ms   p99  19.8 ms   23 outbound calls
         candidate p50   8.1 ms   p95  71.7 ms   p99  83.4 ms   20 outbound calls
DIFF     7 divergences
         VALUE_DRIFT        HIGH     ord-01  $.total                10.01 -> 10.00
         VALUE_DRIFT        HIGH     ord-04  $.total                42.01 -> 42.00
         VALUE_DRIFT        HIGH     ord-11  $.total                8.01 -> 8.00
         SIDE_EFFECT_DIFF   CRITICAL ord-03  POST /webhooks/billing 1 -> 0
         SIDE_EFFECT_DIFF   CRITICAL ord-08  POST /webhooks/billing 1 -> 0
         SIDE_EFFECT_DIFF   CRITICAL ord-17  POST /webhooks/billing 1 -> 0
         LATENCY_REGRESSION MEDIUM   ord-05  p99 ms                 19.82 -> 83.42
CODEGEN  ShadowForkRegressionTest.java with 7 tests
AUDIT    traceproof.evidence.v1, productionWritesBlocked=true
         sha256 b66b08cc2f10ac4860ab216255407e5924997edf3b482b912ec929b72dd644b0
         shadowfork-audit-run-95bb23c2.json
TEARDOWN 2 taps stopped, 0 errors

VERDICT  REGRESSED (exit code 2)
```

| Flag | Effect |
|---|---|
| `--strict` | Exit with `2` on `REGRESSED` and `0` on `VERIFIED`, for use as a CI gate |
| `--fixed` | Use a candidate without the planted bugs, to see `VERIFIED` |

To skip the build, download the JAR from the
[latest release](https://github.com/shariquefaizi94-beep/shadowfork-mcp/releases/latest). You still need Java 21.

## Run it in CI

No MCP client needed. New in 0.2.0, so build from source until that is released. With two Docker images:

```bash
java -jar target/shadowfork-mcp-0.1.0.jar --replay --traffic=traffic.ndjson \
  --baseline-image=shop/orders:current --candidate-image=shop/orders:patched
```

With two services that are already running, start the baseline with `DOWNSTREAM_BASE_URL=http://127.0.0.1:9001` and
the candidate with `DOWNSTREAM_BASE_URL=http://127.0.0.1:9002`, then:

```bash
java -jar target/shadowfork-mcp-0.1.0.jar --replay --traffic=traffic.ndjson \
  --baseline-url=http://127.0.0.1:8081 --candidate-url=http://127.0.0.1:8082 \
  --baseline-tap-port=9001 --candidate-tap-port=9002 --downstream-routed
```

Leave `--downstream-routed` out if the services still call their real downstreams: those calls then happen for real
and are not compared. If the services run in containers, they cannot reach `127.0.0.1` on your machine, so set
`--shadowfork.sandbox.tap-bind-address=0.0.0.0` on a trusted network and point them at your host.

The exit code is `0` for `VERIFIED`, `2` for `REGRESSED` and `1` if the comparison could not run. `shadowfork-report/`
gets `report.md` (for a pull request comment), `audit.json` and, when there are differences to test, a JUnit class.
These files hold values from your services, so check them before you share them. `--replay --help` lists every option.

## How it works

```mermaid
flowchart LR
    capture[NDJSON or HAR capture] --> ingest[Ingest and scrub]
    ingest --> replay[Replay engine<br/>virtual threads]
    subgraph sandbox [Sandbox: Docker or endpoint pair]
        baseline[Baseline] --> tapA[Side-effect tap]
        candidate[Candidate] --> tapB[Side-effect tap]
    end
    replay --> baseline
    replay --> candidate
    replay --> diff[Semantic diff]
    tapA --> diff
    tapB --> diff
    diff --> verdict{VERIFIED or<br/>REGRESSED}
    verdict --> junit[JUnit 5 regression test]
    verdict --> audit[TraceProof evidence bundle]
```

## Connect it

**Claude Code or Cursor, over STDIO.** Put this in `.mcp.json` (Claude Code) or `.cursor/mcp.json` (Cursor) with the
absolute path of your JAR:

```json
{
  "mcpServers": {
    "shadowfork": {
      "command": "java",
      "args": [
        "-jar",
        "/absolute/path/to/shadowfork-mcp/target/shadowfork-mcp-0.1.0.jar",
        "--spring.profiles.active=stdio"
      ]
    }
  }
}
```

**Streamable HTTP**, at `http://127.0.0.1:8095/mcp`:

```bash
java -jar target/shadowfork-mcp-0.1.0.jar
```

The HTTP server has no authentication and can start containers and read files, so it only accepts connections from
your own machine, and it refuses requests whose `Host` or `Origin` names another site, which blocks DNS rebinding.
Put authentication in front of it before you change `server.address`, and add your host name to
`shadowfork.http.allowed-hosts`.

## Tools and resources

| Tool | What it does |
|---|---|
| `ingest_traffic` | Loads an NDJSON or HAR capture and scrubs it |
| `fork_sandbox` | Starts two images (`DOCKER`) or attaches to two running services (`ENDPOINT_PAIR`) |
| `run_replay` | Sends every request to both sides, 1 to 256 at a time |
| `analyze_diff` | Classifies the differences and returns a verdict |
| `generate_regression_test` | Returns a JUnit 5 class that asserts the baseline behavior behind each difference |
| `teardown_sandbox` | Removes containers, network and taps |

| Resource | Content |
|---|---|
| `shadowfork://runs/{runId}/report` | Full report as a `traceproof.evidence.v1` bundle |
| `shadowfork://runs/{runId}/side-effects` | Outbound calls of both sides, per request |

An NDJSON capture has one request per line. Only `path` is required:

```json
{"id":"ord-01","method":"POST","path":"/api/orders/quote","headers":{"Content-Type":"application/json"},"body":{"sku":"MUG-01"}}
```

## Prepare your service

1. **Read the downstream address from `DOWNSTREAM_BASE_URL`** (or name another variable with `downstreamEnv`). In
   Docker mode ShadowFork sets it to the tap. For an endpoint pair, set it yourself to the tap URLs that `fork_sandbox`
   returns, then pass `downstreamRoutedToTaps: true`.
2. **Forward the `X-ShadowFork-Correlation-Id` header** on outbound calls. Without it, calls are compared for the run as
   a whole and not per request.
3. **Give it sandbox credentials if it checks them.** Captured ones are stripped, so set
   `shadowfork.replay.extra-headers`. If both sides answer 401 or 403, the replay summary warns you.

## What counts as a difference

| Type | Meaning | Severity |
|---|---|---|
| `TRANSPORT_ERROR` | One or both sides did not respond | CRITICAL |
| `STATUS_CHANGE` | Different HTTP status | CRITICAL if it newly fails, else HIGH |
| `SCHEMA_BREAK` | Field removed or type changed; field added | HIGH; LOW if added |
| `VALUE_DRIFT` | Different value | HIGH |
| `SIDE_EFFECT_DIFF` | Outbound call dropped, added or changed | CRITICAL; HIGH or LOW for payload changes |
| `LATENCY_REGRESSION` | p99 is over 1.5 times the baseline and at least 25 ms slower | MEDIUM; LOW if only one request is slow |

`MEDIUM` and above make the verdict `REGRESSED`. Thresholds, ignored paths (`$.a.b`, `$.list[*].c`, `$..anywhere`) and
the fail level are in [`application.yml`](src/main/resources/application.yml).

## Limits

- **Only calls to the injected address are captured.** ShadowFork does not firewall the containers. A service with a
  hard-coded production URL or database can still reach it, so run it with sandbox settings. `productionWritesBlocked`
  in the evidence covers the tapped calls only, and is `false` for an endpoint pair unless you confirmed the routing.
- **Scrubbing goes by name.** Auth headers and fields such as `email`, `token` or `cardNumber` are redacted. Personal
  data in free text or under other names is not.
- **Dates count as noise.** All ISO 8601 date-times are treated as equal, so a wrong one is not reported.
- **Order is not preserved** above a concurrency of 1. Use 1 if requests depend on each other.
- **The SHA-256 digest is not a signature.** It shows that a bundle changed only if you keep the digest elsewhere.
- Corpora and runs are kept in memory, the latest 50 of each.

## Development

```bash
mvn -B clean test
python3 scripts/stdio_smoke.py target/shadowfork-mcp-0.1.0.jar   # after mvn package
```

The tests also compile the generated JUnit class and run it: it has to pass on `orders-v1` and fail on `orders-v2`. The
Docker tests are skipped if there is no Docker daemon.

### Releasing

1. Set the version in `pom.xml`, `application.yml`, `TraceProofExporter`, `DemoCommandRunner`, `server.json` (also in the
   download URL),
   `packaging/manifest.json` and `CHANGELOG.md`.
2. Push a tag such as `v0.1.0`. The release workflow tests, builds and publishes the GitHub release.
3. Download `server.json` from that release, which has the bundle's checksum filled in. In the same folder, run
   `mcp-publisher login github`, then `mcp-publisher publish`.

Built with Spring Boot 4.2, Spring AI 2.1 and Testcontainers 2.

## License

[MIT](LICENSE), Copyright (c) 2026 Sharique Faizi
