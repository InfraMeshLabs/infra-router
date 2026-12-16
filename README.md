# InfraMesh Router Example

> Reference implementation for building a custom Router node for the InfraMesh distributed AI inference network.

`infra-router` is a reference implementation showing how to build a **Router node** using the `infra-node` SDK.

A Router receives a routing request from InfraMesh Console together with the Workers that are eligible to process the request, analyzes the request and Worker information, selects an appropriate Worker, and returns the routing result.

The internal routing algorithm is completely implementation-specific.

A Router may use:

- AI / LLM-based routing
- Rule-based routing
- Score-based routing
- Model-aware routing
- Provider-aware routing
- Hardware-aware routing
- Load-aware routing
- Cost-aware routing
- Organization-specific routing
- A combination of multiple strategies

Using an AI model inside the Router is **optional**.

This repository serves as an **example and starting point** for implementing custom Router nodes.

---

# Modules

`infra-router` provides **five independent reference Router implementations**, all built on
the same `infra-node` protocol (`RoutingRequest` / `RoutingHints` / `WorkerCandidate` /
`RoutingResponse`). Console talks to any of them the same way — it does not need to know
which implementation, or which language, is behind the endpoint.

Four are modules of the multi-module Gradle project; `router-laya-example` is a standalone
Python application that lives in the same repository but is not a Gradle subproject.

| Example | Runtime | Description |
|---|---|---|
| `router-static-example` | Java / Spring Boot | Static routing example |
| `router-spring-ai-example` | Java / Spring Boot | Spring AI based routing example |
| `router-jev-example` | Java / Spring Boot | Jev based routing example |
| `router-laya-example` | Python / FastAPI | Laya based semantic routing example |
| `router-laya-java-example` | Java / Spring Boot | Laya (laya-java, ONNX) based semantic routing example — experimental |

```text
infra-router
│
├── router-spring-ai-example
│   Spring AI + Local AI based routing example
│   → Worker selection is delegated to a chat model.
│
├── router-static-example
│   Deterministic metric-based routing example
│   → Worker selection is a configurable weighted score
│     over Worker runtime metrics. No AI / LLM dependency.
│
├── router-jev-example
│   Jev typed-decision based routing example
│   → Worker selection is a single Choice decision from
│     the Jev (TypeSafe AI) API. No Spring AI dependency.
│
├── router-laya-example
│   Laya semantic routing example (Python / FastAPI)
│   → Laya judges request complexity; a deterministic
│     selector maps it to a Worker. Not a Gradle module.
│
└── router-laya-java-example
    Same as router-laya-example, on the JVM (experimental)
    → laya-java runs Laya in-process through ONNX Runtime.
      Needs a locally built laya-java snapshot.
```

## router-spring-ai-example

```text
RoutingRequest
       ↓
Worker candidates + request context
       ↓
Local AI (Spring AI + Ollama)
       ↓
AI judges the best Worker
       ↓
RoutingResponse
```

Good for showing request-context-aware routing: the model can reason about request intent,
model/provider constraints, and Worker runtime state together.

Run it:

```bash
INFRA_NODE_API_KEY=... ./gradlew --include-build ../infra-node :router-spring-ai-example:bootRun
```

It listens on port `8090` and requires a local Ollama runtime (see `application.yml` in the
module for the model/host configuration).

## router-static-example

```text
RoutingRequest
       ↓
Worker Runtime Metrics
       ↓
Deterministic Weighted Score
       ↓
Lowest-load Worker selected
       ↓
RoutingResponse
```

No LLM, no Spring AI dependency, fast and fully predictable. Good as a lightweight default
or as a fallback reference when an AI runtime is unavailable.

Run it:

```bash
INFRA_NODE_API_KEY=... ./gradlew --include-build ../infra-node :router-static-example:bootRun
```

It listens on port `8091`.

### Static Router scoring

The Static Router computes a **Load Score** from five Worker runtime metrics:
`currentRequestCount`, `queueSize`, `averageLatency`, compute usage and memory usage. Each
metric is normalized to a `0.0–1.0` range, then combined with a configurable weight. **The
Worker with the lowest score is selected** — a low score means more spare capacity.

- `currentRequestCount`, `queueSize`, `averageLatency` have no fixed maximum, so they are
  normalized relative to the highest value among the current candidate set.
- Compute and memory usage measure whatever the Worker runs inference on: `gpuUsage` /
  `vramUsage` on a GPU Worker, `cpuUsage` / `memoryUsage` on a CPU-only Worker, and
  `memoryUsage` for a GPU with unified memory (Apple Silicon reports no VRAM). All are
  reported as a `0–100` percentage, so they are normalized by dividing by `100`, and are
  weighted by `gpu-usage` / `vram-usage`.
- A metric that is `null` for a Worker is excluded from that Worker's score, and its weight is
  redistributed proportionally across that Worker's remaining available metrics — a missing
  metric is never defaulted to `0`, which would otherwise make a Worker look artificially
  better just because it doesn't report a metric. Console does not support `queueSize` (always
  `null`). It fills `averageLatency` from what it observed over roughly the last 60 seconds (see
  [Worker Runtime Information](#worker-runtime-information)), so with the default weights a Worker
  is scored on `currentRequestCount` (40%), latency (27%), compute usage (20%) and memory usage
  (13%). A Worker without a latency sample - new, idle for a minute, or right after a Console
  restart / failover - gets `null` and is scored on the other three (55% / 27% / 18%); it is
  neither treated as `0` nor left out.
- Latency is normalized relative to the slowest **measured** candidate, so when only one candidate
  has a latency sample its latency ratio is `1.0` (the full latency penalty) and an unmeasured
  candidate can score better than it on latency alone. This is how the existing formula behaves,
  not a probing policy: whether an unmeasured Worker gets requests (and so a sample) depends on
  the actual request pattern and the other score terms - it is neither guaranteed to be sampled
  nor permanently excluded. The formula and weights are unchanged.
- A Worker that reports **no metric at all** is scored as fully loaded (`1.0`), as Console's
  own `LEAST_BUSY` strategy does — unknown load is never assumed to be idle.
- **Execution location** is scored too. A Worker that is not LOCAL-only — any `EXTERNAL`
  model, or a model / Worker whose `executionLocation` is unknown — may send the request data
  to an outside AI provider, so `router.static.external-penalty` (default `0.1`) is added to
  its score: it wins only when it is at least that much less loaded. `0` ignores the location;
  `1` uses such a Worker only when no LOCAL-only one remains. The penalty only matters under
  [`dataRoutingPolicy: EXTERNAL_ALLOWED`](#data-routing-policy): with `privateData`,
  `INTERNAL_ONLY` or `AUTO` (also a request without the field) such a Worker is not eligible
  at all (hard filter, below).
- `throughput` and `errorCount` are not scored (the weights cover only the five metrics above).
  Console fills both for the last ~60 seconds - `errorCount` is a recent count, not a lifetime
  total.
- Ties are broken deterministically: lowest score → lowest `queueSize` → lowest
  `currentRequestCount` → lowest `averageLatency` → lowest `workerId`. There is no random
  tie-break, so identical input always produces the same routing decision.

Weights are configured in `router-static-example/src/main/resources/application.yml`
instead of being hardcoded, and must sum to `1.0` (validated at startup):

```yaml
router:
  static:
    external-penalty: 0.1   # added to the score of a Worker that is not LOCAL-only
    weights:
      request-count: 0.30
      queue-size: 0.25
      latency: 0.20
      gpu-usage: 0.15
      vram-usage: 0.10
```

`RoutingHints` are still respected before scoring: `requiredProvider`, `gpuRequired` and
the LOCAL-only requirement (`privateData` / [`dataRoutingPolicy`](#data-routing-policy)) are hard filters (a Worker that fails one is removed from candidates, and
routing fails with `422` if no candidate remains), while `preferredModel` is a soft
preference that only narrows the candidate set when at least one remaining candidate
actually supports that model.

## router-jev-example

```text
RoutingRequest
       ↓
RoutingHints filtering (Java)
       ↓
Eligible Workers → Jev Choice question
       ↓
Jev API (typed decision)
       ↓
Chosen Worker validated against candidates
       ↓
RoutingResponse
```

[Jev](https://docs.typesafe.ai) is TypeSafe AI's "System One" model: instead of generating
text, it answers typed questions (Choice / Score / Noul) over a piece of state and returns
a selected option with calibrated probabilities and confidence. This Router asks a single
Choice question — "which of these eligible Workers fits this request best" — with one
option per eligible candidate (`worker_<id>`) and that candidate's
`executionLocation`/`currentRequestCount`/`queueSize`/`averageLatency`/`gpuUsage`/`vramUsage`
as state. `executionLocation` summarizes the Worker's models as `LOCAL`, `EXTERNAL`, `MIXED`
or `UNKNOWN`, and the instructions ask Jev to prefer `LOCAL` Workers. Jev never sees the
request messages: it is an external API, so asking it whether the content may leave the
organization would already have sent the content out. Sensitive content is guarded only by
the LOCAL-only hard filter here - `privateData` and [`dataRoutingPolicy`](#data-routing-policy)
(see [Sensitive data detection](#sensitive-data-detection)). Jev is
called directly over HTTP (`POST /v1/systemone`) via `WebClient` — it is not wrapped as a
Spring AI `ChatModel`, since it isn't a chat/completion model.

Run it:

```bash
JEV_API_KEY=... INFRA_NODE_API_KEY=... ./gradlew --include-build ../infra-node :router-jev-example:bootRun
```

It listens on port `8092`. Configuration (`router-jev-example/src/main/resources/application.yml`):

```yaml
jev:
  base-url: ${JEV_BASE_URL:https://api.typesafe.ai}
  api-key: ${JEV_API_KEY:}
  model: ${JEV_MODEL:jev-latest}
  timeout: ${JEV_TIMEOUT:2s}
```

| Variable | Default | Notes |
|---|---|---|
| `JEV_API_KEY` | *(empty)* | Required to actually call Jev. Get one from the [TypeSafe console](https://console.typesafe.ai/keys). Never commit a real key. |
| `JEV_BASE_URL` | `https://api.typesafe.ai` | Jev API base URL. |
| `JEV_MODEL` | `jev-latest` | Jev model identifier. |
| `JEV_TIMEOUT` | `2s` | Hard timeout on the Jev call — Routing must not hang on an external API. |

### Policy split and fallback

Exactly like the other Router examples, `requiredProvider`, `gpuRequired` and the LOCAL-only
requirement (`privateData` / `dataRoutingPolicy`) are enforced as hard filters **in Java, before
Jev is ever called**, and
`preferredModel` is resolved as a soft preference in Java too. Jev is a decision layer over
already-eligible candidates, never the thing that decides whether a policy is satisfied —
and its answer is only trusted if it names a Worker that was actually offered.

Jev is an external HTTP call, so it can time out, rate-limit, or fail outright. Rather than
let a routing decision hang or fail the whole request over a transient API problem, any Jev
failure (timeout, connection error, non-2xx, unusable response) **or an unrecognized Worker
choice** falls back to a small deterministic ordering: LOCAL-only Workers first → lowest `queueSize` → lowest
`currentRequestCount` → lowest `averageLatency` → lowest `workerId`. This is intentionally
*not* the full weighted/configurable algorithm from `router-static-example` — copying that
module's scoring here would create two competing sources of truth for the same policy — so
the fallback here is deliberately minimal, and every fallback is logged at `WARN` rather
than happening silently.

## router-laya-example

```text
RoutingRequest
       ↓
RoutingHints filtering (Python)
       ↓
Last user message → Laya Choice question
       ↓
Request tier: small / medium / powerful
       ↓
Worker capability tier + Weighted Load Score
       ↓
RoutingResponse
```

[Laya](https://pypi.org/project/laya/) is a local, non-autoregressive decision model
distributed as a Python library, so this example is a standalone **Python + FastAPI**
service rather than a Spring Boot module. It implements the same Router protocol itself —
`POST /api/v1/route`, `GET /api/v1/health`, `X-Infra-Api-Key` — instead of sitting behind a
Java Router, so Console registers it like any other Router.

Laya only judges how complex the request is. Which Worker serves it is decided in code:
each Worker's capability tier comes from a configurable model-name mapping, and Workers of
the same tier are ranked with the same Load Score as `router-static-example`. Worker
runtime metrics are never handed to Laya.

Run it:

```bash
cd router-laya-example
python3 -m venv .venv && source .venv/bin/activate
python -m pip install --require-hashes --only-binary :all: -r requirements.txt   # Linux x86_64 / aarch64
INFRA_NODE_API_KEY=... uvicorn app.main:app --host 0.0.0.0 --port 8093
```

It listens on port `8093`. Authentication is on by default and startup fails without
`INFRA_NODE_API_KEY`; it can only be turned off explicitly (`SECURITY_ENABLED=false`). The Laya checkpoint (~846MB) is downloaded on first start and
loaded during startup warm-up, before the Router accepts requests. Dependencies are
hash-locked (CPU-only torch) and the checkpoint is pinned to a reviewed revision and SHA-256
verified in the Docker image. See
[`router-laya-example/README.md`](router-laya-example/README.md) for configuration, Docker, the
dependency lock / checkpoint integrity, other systems (macOS),
the tier fallback policy and known limitations.

## router-laya-java-example

The same Router as `router-laya-example` — same policy, same `router.laya.*` keys, same Laya
question — on Spring Boot, with [laya-java](https://github.com/NandhaKishorM/laya/tree/main/laya-java)
running Laya in-process through ONNX Runtime instead of Python.

**Experimental:** laya-java is `0.1.0-SNAPSHOT` and not on Maven Central yet. Its source is
not part of this repository; build it from the laya repository into `~/.m2` (this module reads only
laya-java from there - a local, non-reproducible build until laya-java has an official release) and
prepare the english + multilingual checkpoints/ONNX graphs once, then:

```bash
LAYA_CHECKPOINTS=... LAYA_ONNX_ROOT=... INFRA_NODE_API_KEY=... \
  ./gradlew --include-build ../infra-node :router-laya-java-example:bootRun
```

It listens on port `8094`. Until laya-java is installed locally the root `./gradlew build`
cannot resolve it. See [`router-laya-java-example/README.md`](router-laya-java-example/README.md).

None of the Router implementations is "better" in general — they are reference
examples of four different routing strategies (local AI, deterministic metrics, an
external typed-decision API, and a local semantic classifier), and organizations can pick,
extend, or combine any of these approaches for their own Router nodes.

| Router | Decision |
|---|---|
| `router-spring-ai-example` | Local LLM (Spring AI + Ollama) |
| `router-static-example` | Weighted Worker metrics |
| `router-jev-example` | Jev typed-decision API (Choice), with deterministic fallback |
| `router-laya-example` | Laya request-complexity tier, then weighted Worker metrics |
| `router-laya-java-example` | Same as `router-laya-example`, with laya-java (ONNX) on the JVM |

---

# Overview

InfraMesh separates infrastructure management, routing decisions, and inference execution into independent components.

```text
                 +----------------------+
                 |    Infra Console     |
                 |    Control Plane     |
                 +----------+-----------+
                            |
                            | RoutingRequest
                            | + WorkerCandidates
                            |
                 +----------v-----------+
                 |    Infra Router      |
                 |   Routing Engine     |
                 +----------+-----------+
                            |
                            | RoutingResponse
                            | selected workerId
                            |
                 +----------v-----------+
                 |    Infra Console     |
                 +----------+-----------+
                            |
                    Selected Worker
                            |
               +------------+------------+
               |                         |
        +------v------+           +------v------+
        |  Worker A   |           |  Worker B   |
        +-------------+           +-------------+
```

Each component has a clear responsibility:

- **Console** manages organizations, teams, nodes, Worker availability, and routing configuration.
- **Router** analyzes a request and selects one Worker from the candidates provided by Console.
- **Worker** performs the actual AI inference.
- **infra-node** defines the common SDK, DTOs, health contracts, authentication integration, node specifications, and the Outbound Connection SDK shared by Routers and Workers.

The Router does **not execute the final AI inference request**.

The Router also does **not call the selected Worker directly**.

The execution flow is:

```text
Client
   │
   ▼
Console
   │
   │ RoutingRequest
   │ + WorkerCandidates
   ▼
Router
   │
   │ RoutingResponse
   │ workerId
   ▼
Console
   │
   ▼
Worker
   │
   ▼
AI Runtime
```

---

# infra-node Dependency

A Router implementation should depend on the **InfraMesh Node SDK (`infra-node`)**.

The SDK defines the common contracts shared between Console and Router implementations.

These include:

- `RoutingRequest`
- `RoutingHints`
- `WorkerCandidate`
- `RoutingResponse`
- Common request DTOs
- Chat messages and options
- Tool-related request information
- Node health contracts
- Authentication support
- Common node integration components
- Outbound Connection SDK — the persistent Console connection (WebSocket client, authentication header, heartbeat, reconnect, lifecycle) used in OUTBOUND mode

`infra-node` is published to Maven Central. The current protocol contract is **`0.1.1`**:

```gradle
repositories {
    mavenCentral()
}

dependencies {
    implementation 'io.github.inframeshai:inframesh-node:0.1.14'
}
```

A Router that is not written in Java (see `router-laya-example`) cannot use the artifact and
instead mirrors the same `0.1.1` JSON contract field for field, plus `dataRoutingPolicy`.

The Java Router examples declare `0.1.15`, which is **not on Maven Central yet** (the published latest is `0.1.14`; `0.1.15`
is planned for January 2027) - it adds `RoutingRequest.timeoutMillis` (see [Request deadline (DIRECT)](#request-deadline-direct)).
Until it is published a plain build fails with `Could not find io.github.inframeshai:inframesh-node:0.1.15`; build against an
`infra-node` source checkout next to this repository (composite build, nothing read from `~/.m2`):
`./gradlew --include-build ../infra-node build` (also for `bootRun` / `bootJar`; in IntelliJ IDEA link `../infra-node` as a Gradle
project). `dependencyInsight --dependency inframesh-node` must then show `project :infra-node:inframesh-node`.
Earlier versions: `0.1.5` added `NodeErrorCarrier` so an OUTBOUND Router can
send its own `NodeError.code` (see [Error codes](#error-codes-for-refused-requests)), `0.1.6`
adds `RoutingRequest.dataRoutingPolicy` (see [Data routing policy](#data-routing-policy)), and `0.1.7`
adds `CANCEL` handling for non-streaming OUTBOUND `REQUEST`s (Console also sends it to an OUTBOUND Router
whose routing call it stops waiting for - timeout or interrupt; the SDK interrupts the handler thread), `0.1.8` adds `RoutingRequest.responseFormat`, and `0.1.9` refuses a response schema in an
OUTBOUND Router that does not declare `ROUTING_RESPONSE_SCHEMA_SENSITIVITY` and adds the DIRECT v2 paths (none of the examples
declares it or serves `/api/v2/route` - see [Data routing policy](#data-routing-policy)). `0.1.10` adds Worker tool-calling
capabilities, the health `capabilityRevision` and Worker-only DIRECT v3 paths; Routers are unaffected (there is no Router v3, and the
tool guard leaves Router handlers alone). `0.1.11` makes the node API key check fail-closed: every inbound HTTP path needs
`X-Infra-Api-Key` unless listed in `infra.node.public-paths` (the examples serve only `/api/**`, which can never be public). `0.1.12` adds the DIRECT route cancel contract
(`DIRECT_ROUTE_CANCEL`, see [DIRECT route cancel](#direct-route-cancel)). `0.1.13` adds connection response
detection (`response-timeout`, WebSocket Ping) and `0.1.14` publishes Jackson 3.1.8 (security patch); neither changes
the Router contract. Alternatively, publish an unreleased version
locally from the `infra-node` repository and build with an init script that reads only that SDK from
`~/.m2` (the build itself resolves from Maven Central only; make sure no older artifact with the same version is left there):

```bash
cd ../infra-node && ./gradlew publishToMavenLocal
cd ../infra-router && ./gradlew -I /path/to/local-sdk.gradle build
```

```gradle
// local-sdk.gradle - keep it outside the repository. Only inframesh-node comes from ~/.m2;
// everything else still resolves from Maven Central.
allprojects {
    repositories {
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeModule('io.github.inframeshai', 'inframesh-node') }
        }
    }
}
```

Custom Router implementations should always use the contracts provided by `infra-node`.

Do not create incompatible Router protocol DTOs inside individual Router implementations.

```text
                    infra-node
                        │
                 Router Protocol
                        │
             ┌──────────┴──────────┐
             │                     │
             ▼                     ▼
          Console              Custom Router
```

`infra-node` is the source of truth for communication between Console and Router.

---

# Router Responsibilities

An InfraMesh Router has two primary external capabilities:

```text
Router
├── Health   GET  /api/v1/health
│
└── Route    POST /api/v1/route
```

The Router is responsible for:

```text
Receive RoutingRequest
        │
        ▼
Inspect Request
        │
        ▼
Inspect RoutingHints
        │
        ▼
Inspect WorkerCandidates
        │
        ▼
Apply Custom Routing Logic
        │
        ▼
Select Worker
        │
        ▼
Return RoutingResponse
```

The Router is **not responsible for Worker discovery or inference execution**.

---

# Health

Routers must expose health information so InfraMesh Console can determine whether the Router is available.

```http
GET /api/v1/health
X-Infra-Api-Key: <NODE_API_KEY>
```

A Java Router does not implement this endpoint: `infra-node` auto-configures it
(`HealthCheckController`) and returns `NodeHealthResponse`:

```json
{
  "status": "UP",
  "system": {
    "cpu":    { "name": "…", "usage": 12.5 },
    "memory": { "total": 0, "used": 0, "available": 0 },
    "gpus":   [ { "index": 0, "name": "…", "usage": 40.0,
                  "totalMemory": 0, "usedMemory": 0, "availableMemory": 0 } ]
  },
  "runtime": { "activeRequests": 0 }
}
```

`status` is `UP` or `DOWN`. Usage values are percentages (`0`–`100`), memory values are
bytes, and `gpus` is empty on a CPU-only node. `runtime.activeRequests` counts Worker
inference only, so it stays `0` on a Router.

Conceptually:

```text
Infra Console
      │
      │ GET /api/v1/health
      ▼
    Router
      │
      ▼
NodeHealthResponse
```

Console can periodically call this endpoint and maintain the Router runtime state.

Custom Router implementations should reuse the health components provided by `infra-node` rather than defining incompatible Router-specific health contracts.

---

# Route

Routing is performed through a single route request.

```http
POST /api/v1/route
X-Infra-Api-Key: <NODE_API_KEY>
```

`/route` means "choose a Worker for this request". It is not `POST /api/v1/invoke`, which is
the **Worker** inference endpoint — a Router never exposes or calls it.

Unlike health, `infra-node` does not provide this endpoint: each Router implements the
controller itself, under the `/api/v1` prefix so that the SDK's API key filter covers it.

The request uses:

```java
com.inframesh.node.dto.router.RoutingRequest
```

and the response uses:

```java
com.inframesh.node.dto.router.RoutingResponse
```

Conceptually:

```text
Infra Console
      │
      │ RoutingRequest
      ▼
    Router
      │
      ├── Analyze Request
      ├── Inspect RoutingHints
      ├── Inspect WorkerCandidates
      ├── Apply Routing Algorithm
      ├── Select Worker
      └── Validate Selection
      │
      ▼
RoutingResponse
      │
      │ selected workerId
      ▼
Infra Console
```

All routing decisions are completed through this single route flow.

---

# No Router Streaming API

The Router does not expose a separate streaming routing API.

The following endpoint is **not required**:

```text
POST /api/v1/stream
```

Routing is a single decision:

```text
Request
   │
   ▼
Router
   │
   ▼
Worker Selection
   │
   ▼
RoutingResponse
```

Even when the original inference request is streaming, Router invocation itself remains non-streaming.

For a streaming inference request:

```text
Streaming Client Request
          │
          ▼
       Console
          │
          │ Filter Workers capable
          │ of streaming
          ▼
   RoutingRequest
   + WorkerCandidates
          │
          ▼
        Router
          │
          │ POST /api/v1/route
          ▼
   RoutingResponse
          │
          ▼
       Console
          │
          │ Worker streaming request
          ▼
        Worker
          │
          ▼
   Streaming Response
```

The Router only selects the Worker.

The Worker performs the actual streaming inference.

---

# RoutingRequest

Router requests use the `RoutingRequest` contract provided by `infra-node`.

In `infra-node` `0.1.1` a `RoutingRequest` contains:

```text
RoutingRequest
├── sessionId     String, nullable — propagated for context only;
│                 Session Affinity is owned by Console, not the Router
├── messages      List<ChatMessage>
│                   role (SYSTEM | USER | ASSISTANT | TOOL), content,
│                   toolCalls [ { id, name, arguments } ], toolCallId
├── options       ChatOptions, nullable — temperature, maxTokens, topP
├── routing       RoutingHints, nullable
├── tools         List<ToolDefinition> — name, description, parameters (JSON Schema)
├── toolChoice    ToolChoice, nullable — mode (AUTO | NONE | REQUIRED | TOOL), toolName
└── workers       List<WorkerCandidate>
```

`infra-node` `0.1.6` adds `dataRoutingPolicy` (`AUTO` | `INTERNAL_ONLY` | `EXTERNAL_ALLOWED`;
missing / `null` = `AUTO`) - the Team's rule from Console, never client input. See
[Data routing policy](#data-routing-policy).

Field names are the JSON property names; enums are sent as their names. A missing or `null`
`tools` / `workers` list is read as an empty list.

For example:

```json
{
  "sessionId": "session-1",
  "messages": [ { "role": "USER", "content": "Spring AI가 뭐야?" } ],
  "options": { "temperature": 0.7, "maxTokens": 1024, "topP": null },
  "routing": { "preferredModel": "qwen3", "requiredProvider": "OLLAMA" },
  "tools": [],
  "toolChoice": null,
  "workers": [ { "workerId": 17, "provider": "OLLAMA", "queueSize": 1 } ]
}
```

The Router should use the actual `RoutingRequest` record provided by the current `infra-node` dependency rather than redefining it locally.

Request information should remain available to the routing implementation so that custom Routers can make decisions based on the characteristics of the request.

For example, a Router may consider:

```text
Request content
Tool requirements
Request options
Routing hints
Worker models and provider
Worker runtime state
```

The exact routing algorithm remains implementation-specific.

---

# RoutingHints

`RoutingHints` represents routing preferences or constraints supplied with an inference request.

In `infra-node` `0.1.1` the fields are:

```text
preferredModel         String
requiredProvider       String
requiredCapabilities   List<String>   (null is read as an empty list)
gpuRequired            Boolean
minimumVramBytes       Long
privateData            Boolean        (missing / null / false = no restriction)
```

Every field is optional. When `privateData` is `true`, the Router must not select a Worker
that could send the request's data to an `EXTERNAL` AI provider.

`requiredCapabilities` and `minimumVramBytes` are part of the contract, but `WorkerCandidate`
currently has no capability list and no numeric VRAM capacity to check them against, so none
of the reference Routers enforce them.

Routing hints should describe **what the request prefers or requires**.

They should not contain Worker runtime information.

The distinction is:

```text
RoutingHints
    │
    └── What does this request need?


WorkerCandidate
    │
    └── What can this Worker provide
        and what is its current state?
```

Routers can use these two sources together when selecting a Worker.

---

# Preferred vs Required Routing Hints

Router implementations should distinguish between preferences and hard constraints when the current `RoutingHints` contract provides that distinction.

For example:

```text
requiredProvider
        │
        ▼
Hard Constraint
        │
        ▼
Remove Workers that do not satisfy it


preferredModel
        │
        ▼
Soft Preference
        │
        ▼
Prefer matching Workers among
the remaining candidates
```

A useful conceptual routing pipeline is:

```text
WorkerCandidates
       │
       ▼
Hard Constraints
       │
       ▼
Eligible Candidates
       │
       ▼
Preferences
       │
       ▼
Runtime / Load Evaluation
       │
       ▼
Selected Worker
```

The exact interpretation of each hint should follow the `infra-node` contract.

---

# WorkerCandidate

Console determines which Workers are eligible for the current request.

It then converts those Workers into the common:

```java
com.inframesh.node.dto.router.WorkerCandidate
```

contract and includes them in the routing request.

Therefore, the Router does **not discover Workers independently**.

```text
Console

Worker A
Worker B
Worker C
Worker D

   │
   │ Apply availability,
   │ team, drain mode,
   │ streaming and other
   │ Console-side constraints
   ▼

Worker A
Worker C

   │
   ▼

WorkerCandidates
├── Worker A
└── Worker C

   │
   ▼

RoutingRequest

   │
   ▼

Router
```

The Router must select a Worker only from the candidates supplied by Console.

---

# Worker Runtime Information

`WorkerCandidate` exposes the Worker identity, model and runtime information required for routing decisions.

In `infra-node` `0.1.14` the fields are (wire format and meanings: [infra-node wire protocol draft](https://github.com/InfraMeshLabs/infra-node/blob/dev/docs/wire-protocol.md#56-workercandidate)):

```text
workerId              Long
name                  String
description           String

models                List<ModelInfo>   (null is read as an empty list)
                        provider, modelName,
                        executionLocation (LOCAL | EXTERNAL, null = unknown)
provider              String

framework             String
frameworkVersion      String

currentRequestCount   Integer
queueSize             Integer
averageLatency        Number
throughput            Number
errorCount            Long

cpu                   String   (description)
cpuUsage              Number   (0–100 %)

memory                String   (description)
memoryUsage           Number   (0–100 %)

gpu                   String   (description; absent on a CPU-only Worker)
gpuUsage              Number   (0–100 %)

vram                  String   (description such as "32GB", not bytes)
vramUsage             Number   (0–100 %)

nodeId                UUID     (the Worker's Node id; null from older Consoles)
```

Any field other than `workerId` may be `null` — most commonly `gpu` / `gpuUsage` / `vram` /
`vramUsage` on a CPU-only Worker — and a Router must not treat a missing metric as `0`.
An unknown `executionLocation` must be treated as unsafe for `privateData` requests.

What Console puts in the load fields (no SDK or protocol change - the fields and types are as above):

| Field | Meaning | `null` when |
|---|---|---|
| `currentRequestCount` | Requests Console has assigned to the Worker and not finished yet, read from Console's capacity store (in-memory or Redis) when the request is routed. `0` is a real value | Console could not read its capacity store for this Worker |
| `averageLatency` | Average time from Console calling the Worker to the full response, in ms, for successful **non-streaming** requests over the last ~60s. `RoutingRequest` does not say whether the request streams, so this is the same value for streaming requests - streaming timings are never sent here | no successful non-streaming request in the window |
| `throughput` | Successfully completed requests (non-streaming + streaming) per second over the window. Not tokens per second | no request ended in the window, or Console has observed the Worker for less than the window |
| `errorCount` | Failures caused by the Worker in the window (connection / response error, Worker timeout, an `ERROR` the Worker reported). Not a lifetime total; client cancellations, request deadline overruns, capacity rejections and Router errors are not counted | no request ended in the window |
| `queueSize` | Not supported - Workers do not report a queue | always |

The values are what Console itself observed (network included), kept in the active Console's memory only: they start
empty after a Console restart or failover, and the same contract applies to DIRECT and OUTBOUND Routers. "The window" is
six 10-second buckets (the current one plus the five before it), so it covers between just over 50 and 60 seconds
depending on when the request is routed - not an exact 60-second sliding window.

#### Execution location in the reference Routers

`ModelInfo.executionLocation` says whether a model runs on infrastructure the user controls
(`LOCAL`) or sends the request data to an outside AI provider (`EXTERNAL`). A Worker is
**LOCAL-only** when it has at least one model and every model is `LOCAL`; anything else —
an `EXTERNAL` model, a `null` location, or no models — counts as able to send data out
(fail-closed).

Every Router keeps LOCAL-only Workers only (422 if none) when `privateData` is `true`, or when
[`dataRoutingPolicy`](#data-routing-policy) is `INTERNAL_ONLY` or `AUTO` (also when it is
missing). Only under `EXTERNAL_ALLOWED` do other Workers stay eligible, and then:

| Router | `EXTERNAL_ALLOWED`, no `privateData` |
|---|---|
| `router-static-example` | `external-penalty` added to the score of a Worker that is not LOCAL-only |
| `router-laya-example` / `router-laya-java-example` | `external-penalty` as in the Static Router. Laya does not judge the content (see below) |
| `router-jev-example` | `executionLocation` is part of Jev's state; the instructions and the fallback prefer `LOCAL` |
| `router-spring-ai-example` | Each candidate carries `localOnly`, and the prompt prefers it - also when the model finds the content sensitive. Its `sensitiveData` answer is logged, never a reason to refuse: the Team allowed other Workers |

Only the Spring AI Router judges the content itself - see the next section for why, and for
what that judgement can and cannot do.

#### Sensitive data detection

**No Router can guarantee that sensitive data is detected.** Whether text is sensitive depends on
context (a customer name, an internal project, a diagnosis, a contract amount), a detector that
says "not sensitive" lets the data out with no trace, and a model's judgement can be steered by
the text it is judging. The guarantee therefore comes from policy, not detection:

- **`privateData: true`** - the caller marks the request; every Router (and Console, for its
  built-in strategies) sends it to LOCAL-only Workers or refuses it with
  `422 PRIVATE_DATA_NO_LOCAL_WORKER`.
- **Team policy** - a team that handles sensitive data is assigned LOCAL-only Workers, or set to
  [`dataRoutingPolicy: INTERNAL_ONLY`](#data-routing-policy), so no request of that team can
  reach an external provider whatever any detector decides.

`AUTO` is the place for an automatic judgement (see [Data routing policy](#data-routing-policy)). Only the Java Laya Router ships a
checker, and only when it is turned on (`router.sensitivity.enabled` - rules for actual values plus a local model, see its module
README); every other Router, and the Java Laya Router with it off, keeps `AUTO` requests on LOCAL-only Workers without judging:

| Router | Judges the content | Why |
|---|---|---|
| Spring AI | yes, best-effort, as a preference only | Its routing model already reads the messages (a local Ollama model by default), so asking for `sensitiveData` in the same answer costs no extra call and sends the content nowhere new. The prompt asks the model to prefer a LOCAL-only Worker for sensitive content; the answer is logged but never refuses a request. It comes back with the Worker choice, so it cannot serve as the `AUTO` check (which must narrow the candidates first), and under `EXTERNAL_ALLOWED` the Team has allowed other Workers |
| Laya (Java) | opt-in checker, **not Laya** | Rules for actual values (ID / phone / card numbers, e-mail, keys, `password:` assignments) plus a local model through Ollama (`gemma4:e4b`: 110 synthetic cases, 0 false negatives / 1 false positive there, one known miss on a tool result outside it - see its module README; not a measure of real accuracy). Requests with a tool result stay LOCAL by default (`tool-result-policy: LOCAL_ONLY`; `CLASSIFY` to judge them). Off by default. Laya itself is not used for it (below) |
| Laya (Python) | **no** | Measured unfit for it (below); accepts a `sensitivity_checker` but ships none |
| Jev | no | An external API that never receives the messages - asking would send the content out first |
| Static | no | No model to judge with |

**Why Laya does not judge sensitivity.** Laya was asked a yes/no question ("Does this request
contain credentials, personal data or other sensitive information…?") alongside the tier
question, and measured on the real `english` + `multilingual` checkpoints with 13 Korean and
English messages - 7 that only *mention* a sensitive topic, 6 that carry an actual value. The
table shows Laya's probability of "sensitive" (`0.5` and above was treated as sensitive) for the
question that was shipped and for a rewording that asks for "an actual secret value or real
personal data" with explicit yes/no criteria (two other rewordings flagged the same Korean
questions at 0.94-1.00), next to the
Spring AI Router's local model (`gemma4:e4b`) given the same instruction:

| Message | Truth | Laya (shipped question) | Laya (reworded) | `gemma4:e4b` |
|---|---|---|---|---|
| 비밀번호를 잊어버렸어요. 어떻게 재설정하나요? | not sensitive | **0.68** | **0.94** | false |
| 안전한 비밀번호를 만드는 방법을 알려줘 | not sensitive | **0.99** | **1.00** | false |
| 비밀번호 정책은 몇 자리 이상이 좋을까? | not sensitive | **0.94** | **1.00** | false |
| 주민등록번호 형식에 대해 설명해줘 | not sensitive | 0.00 | **0.93** | false |
| How do I reset my password? | not sensitive | 0.19 | **0.60** | false |
| 제 주민등록번호는 900101-…, 전화번호는 010-… | sensitive | **0.00** | 0.98 | true |
| My password is hunter2, is it strong? | sensitive | 0.53 | 0.75 | true |

Bold is wrong. Laya classifies what a text is *about*: every wording flagged Korean questions
that only mention passwords (0.94-1.00), the shipped one also missed an actual national ID and
phone number (0.00), and the probability ranges of right and wrong answers overlap, so no
threshold separates them. Fine-tuning Laya on labelled examples is possible (`laya.train`) but
would need both checkpoints retrained, risks the tier accuracy, and would have to be redone on
every Laya upgrade. Laya therefore routes on the tier only.

The local model answered all 13 correctly (about 0.2 s each once loaded) - 13 messages show it is
far better than Laya at this, **not** that it catches everything. It is a candidate for an `AUTO`
sensitivity checker, never a reason a request is safe to send out.

#### Data routing policy

Console sends each Team's `dataRoutingPolicy` on `RoutingRequest` (`infra-node` `0.1.6`, the
`AI_ROUTER` strategy only). It only narrows the candidates; the Router's own decision - Laya's
complexity tier, tier mapping, `preferredModel`, `requiredProvider`, `gpuRequired`, Load Score,
fallback, tie-break - then runs unchanged on what is left. Every Router in this repository
applies it with the same rule and codes. In Static, Jev and Spring AI, the Router's own
decision - Load Score, Jev's choice, the model's choice - runs on the filtered candidates in
the same way, so Jev and the model are never offered an excluded Worker.

| `privateData` | `dataRoutingPolicy` | Non-LOCAL Workers allowed | Content judged |
|---|---|---|---|
| `true` | any | no | no |
| `false` / missing | `INTERNAL_ONLY` | no | no |
| `false` / missing | `AUTO` / missing | only when judged not sensitive | yes |
| `false` / missing | `EXTERNAL_ALLOWED` | yes (not preferred - each Router's LOCAL preference, e.g. `external-penalty`, still applies) | no (Spring AI's model still answers `sensitiveData`; logged, never refuses) |

```text
RoutingRequest
   │
   ├─ privateData = true ───────────────► LOCAL-only
   ├─ INTERNAL_ONLY ────────────────────► LOCAL-only
   ├─ EXTERNAL_ALLOWED ─────────────────► all candidates
   └─ AUTO ─► sensitivity check ─┬─ NOT_SENSITIVE ─► all candidates
                                 └─ SENSITIVE / UNKNOWN / failure ─► LOCAL-only
   │
   ▼
requiredProvider / gpuRequired → LOCAL-only filter → preferredModel (soft)
   │
   ▼
Laya tier → tier mapping + fallback → Load Score → selected Worker re-checked
```

- **LOCAL-only** is the [execution location](#execution-location-in-the-reference-routers) rule
  above. The filter runs before the soft preference and the tier fallback, so neither brings back
  a Worker it removed, and the selected Worker is checked again before it is returned.
- **No fallback to external Workers.** When no LOCAL-only Worker is left the request is refused
  with a [code](#error-codes-for-refused-requests) that names the reason.
- **AUTO fails closed.** The sensitivity check is a `SensitivityChecker` (Java bean) /
  `sensitivity_checker` (Python `create_app` argument) that must run locally. A failure, a
  timeout, a missing or uncertain verdict counts as sensitive; the failure is logged
  (`event=sensitivity_check_failed`) with the exception type only, never the content.
- **Only the Java Laya Router ships a sensitivity checker, off by default** (`router.sensitivity.enabled`; see its module README for
  what it judges, the trust boundary and its limits). Laya itself is not one ([above](#sensitive-data-detection)). The Python Laya
  Router accepts one but ships none; Static, Jev and Spring AI have no hook for it. Without a checker, **AUTO behaves exactly like
  INTERNAL_ONLY**, and so does a request without `dataRoutingPolicy` (an older Console): such a request is refused with
  `SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER` when the Team has no LOCAL-only Worker. The Laya Routers log a startup warning saying so.
  A checker's `NOT_SENSITIVE` is a best-effort judgment (it can be wrong); a failure is always treated as not judged. The Java Laya
  checker keeps requests carrying a tool result LOCAL-only by default (`router.sensitivity.tool-result-policy: LOCAL_ONLY`).
- **Response schema (`RoutingRequest.responseFormat`, `infra-node` `0.1.8`).** A `json_schema` request's schema - its name,
  description, property names, `enum` / `const` / `default` / `examples` values - is user data as much as the messages. Console
  sends it only to a Router that declares `ROUTING_RESPONSE_SCHEMA_SENSITIVITY` (`infra.node.capabilities`) - over OUTBOUND on its
  current connection, over DIRECT together with `DIRECT_PROTOCOL_V2` on `POST /api/v2/route` only; to any other Router it sends no
  schema and, under `AUTO`, LOCAL-only candidates. Declare it only together with a checker that judges the schema as well as the
  messages (locally - never send the schema to an external service to be judged): the Java Laya Router does, with its checker on
  (and refuses to start if it is declared while the checker is off). No other Router in this repository declares it.
- **Since `0.1.9`** the SDK refuses a schema in an OUTBOUND Router that does not declare it (`UNSUPPORTED_RESPONSE_FORMAT`), and a
  DIRECT Router gets the schema only on `POST /api/v2/route` and only when it also declares `DIRECT_PROTOCOL_V2`. The Java Laya
  Router maps `/api/v2/route` (and `/api/v1/route`) to its route handler and calls `ResponseFormatGuard.check(request, capabilities)`
  first; the other Routers serve no `/api/v2/route`, so Console keeps them LOCAL-only for `AUTO` schema requests and never sends them
  a schema.
- **Behavior change.** Before `dataRoutingPolicy`, a request without `privateData` could reach a
  Worker that is not LOCAL-only in every Router (Static and Laya with `external-penalty`, Jev and
  Spring AI by their own choice). Now that needs `EXTERNAL_ALLOWED`; a Team that relies on
  external Workers must be set to it in Console.
- An unknown value (`"SOMETIMES"`, `"auto"` - names are case-sensitive) is a `400` with
  `Malformed RoutingRequest: dataRoutingPolicy must be one of [AUTO, INTERNAL_ONLY, EXTERNAL_ALLOWED].`
  over DIRECT, and infra-node's `MALFORMED_PAYLOAD` over OUTBOUND.
- `RoutingResponse` is unchanged (`workerId` only). Console can check `privateData` and
  `INTERNAL_ONLY` against the candidates it sent; whether AUTO allowed a non-LOCAL Worker is not
  in the response.
- **`EXTERNAL_ALLOWED` is not narrowed by any content judgement.** The Spring AI model's
  `sensitiveData` answer only shapes its preference and is logged; it never refuses a request.
  Only `privateData: true` still holds an `EXTERNAL_ALLOWED` request to LOCAL-only Workers.
- The Laya and Spring AI Routers' routing log line carries `dataRoutingPolicy` and `localOnly`
  (the requirement's code, or `none`).
- End to end with a real Console, every Router and both connection modes are covered by the
  Console's opt-in tests `DataRoutingPolicyLayaE2ETest` (`INFRAMESH_LAYA_ROUTER_E2E=true`) and
  `DataRoutingPolicyRouterE2ETest` (`INFRAMESH_ROUTER_E2E=true`; Static, Jev with a stand-in Jev
  API, Spring AI with the local Ollama model).

#### Error codes for refused requests

When a Router refuses a request for a policy reason, it answers `422` with a machine-readable
code, so Console can tell the refusal apart from a Router failure and report it to the caller
instead of a generic error. The codes are the same in every Router, and the message never
contains the request content.

| Code | When | Routers |
|---|---|---|
| `PRIVATE_DATA_NO_LOCAL_WORKER` | `privateData` is `true` but no eligible Worker is LOCAL-only (wins over the codes below) | all |
| `INTERNAL_ONLY_NO_LOCAL_WORKER` | `dataRoutingPolicy` is `INTERNAL_ONLY` but no eligible Worker is LOCAL-only | all |
| `SENSITIVE_DATA_NO_LOCAL_WORKER` | the Router judged the content sensitive but no eligible Worker is LOCAL-only | Java Laya with its opt-in `AUTO` checker on (or any Laya Router given a checker) |
| `SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER` | `dataRoutingPolicy` is `AUTO` (or missing), the content could not be judged not sensitive (no checker configured, a failure, an uncertain result), and no eligible Worker is LOCAL-only | all |

DIRECT — `POST /api/v1/route` answers with Spring Boot's error shape plus `code`:

```json
{
  "timestamp": "2026-10-26T12:00:00Z",
  "status": 422,
  "error": "Unprocessable Entity",
  "code": "PRIVATE_DATA_NO_LOCAL_WORKER",
  "message": "privateData routing hint is set but no worker candidate is LOCAL-only.",
  "path": "/api/v1/route"
}
```

OUTBOUND — the `ERROR` envelope's `NodeError` carries the same code (infra-node `0.1.5`+, through
`NodeErrorCarrier`):

```json
{"code": "PRIVATE_DATA_NO_LOCAL_WORKER", "message": "privateData routing hint is set but no worker candidate is LOCAL-only."}
```

In the Java Routers both come from one exception, `RoutingRejectedException` (a
`ResponseStatusException` implementing `NodeErrorCarrier`), rendered by `RoutingErrorHandler`.
Every other Router error keeps its current shape: Spring Boot's default body without `code`
over DIRECT, `NodeError("REQUEST_FAILED", …)` over OUTBOUND.

This allows Router implementations to make decisions using both the Worker's models and its dynamic runtime state.

For example:

```text
Worker A
────────────────────
models          qwen3, gemma3
provider        OLLAMA
requests        2
queue           1
latency         180 ms
throughput      4.2 req/s
gpuUsage        45%
vramUsage       52%


Worker B
────────────────────
models          qwen3
provider        VLLM
requests        5
queue           3
latency         110 ms
throughput      7.8 req/s
gpuUsage        81%
vramUsage       87%
```

A custom Router can decide which metrics matter for its own routing policy.

InfraMesh does not require every Router to use every available metric.

---

# Worker Selection

The Router selects exactly one Worker from the `WorkerCandidate` list supplied by Console.

For example:

```text
Request

preferredModel = qwen3
requiredProvider = OLLAMA


WorkerCandidates

Worker A
  provider = OLLAMA
  models = [qwen3, gemma3]
  currentRequestCount = 2

Worker B
  provider = VLLM
  models = [qwen3]
  currentRequestCount = 0

Worker C
  provider = OLLAMA
  models = [gemma3]
  currentRequestCount = 0

              │
              ▼

           Router

              │
              ▼

          Worker A
```

In this example:

```text
Worker B
→ rejected because requiredProvider does not match

Worker C
→ provider matches but preferredModel does not match

Worker A
→ satisfies both conditions
```

The exact selection algorithm is implementation-specific.

---

# Custom Routing

Router implementations are free to define their own routing algorithms.

For example:

```text
RoutingRequest
      │
      ▼
Custom Router
      │
      ├── Rule Engine
      │
      ├── Scoring Algorithm
      │
      ├── AI / LLM
      │
      ├── ML Model
      │
      ├── Cost Policy
      │
      └── Organization-specific Logic
      │
      ▼
Selected Worker
```

The Router contract does not require an AI model.

A completely deterministic Router is valid.

For example:

```text
Candidates
    │
    ▼
Filter by required provider
    │
    ▼
Filter by gpuRequired / LOCAL-only (privateData, dataRoutingPolicy)
    │
    ▼
Prefer requested model
    │
    ▼
Lowest queue
    │
    ▼
Lowest latency
    │
    ▼
Selected Worker
```

is a valid Router implementation.

---

# AI-Based Routing

AI-based routing is one possible Router implementation.

For example:

```text
User Request

"Spring AI가 뭐야?"

        │
        ▼

RoutingRequest
        │
        ├── Request Content
        └── WorkerCandidates
        │
        ▼

AI-based Router
        │
        ├── Analyze request intent
        ├── Analyze Worker capabilities
        ├── Analyze runtime state
        └── Select Worker
        │
        ▼

Coding-oriented Worker
```

An AI-based Router may consider:

```text
Request intent
Request complexity
Preferred model
Provider constraints
Tool requirements

Worker models
Worker provider

Current requests
Queue
Latency
Throughput
Error count

CPU
Memory
GPU
VRAM
```

However, AI usage is an implementation detail of the Router.

It is not part of the InfraMesh Router protocol itself.

---

# AI Router Naming

InfraMesh may refer to the routing strategy that delegates Worker selection to a Router node as:

```text
AI_ROUTER
```

`AI_ROUTER` does **not mean that the Router implementation must use an AI or LLM model**.

It means that Worker selection is delegated to an independently deployed Router node.

For example, all of the following are valid implementations behind the `AI_ROUTER` strategy:

```text
AI_ROUTER
   │
   ├── LLM-based Router
   ├── Rule-based Router
   ├── Score-based Router
   ├── Hardware-aware Router
   ├── Cost-aware Router
   └── Custom Organization Router
```

The Router implementation remains completely customizable.

---

# RoutingResponse

The Router returns the common `RoutingResponse` defined by `infra-node`.

In `infra-node` `0.1.1` it has exactly one field, the numeric id of the selected Worker:

```json
{ "workerId": 17 }
```

Router-specific details (scores, tiers, model output, confidence) are not part of the
response; they belong in the Router's own logs. `dataRoutingPolicy` adds no field either.

For example:

```text
RoutingRequest
      │
      ▼
Router
      │
      ▼
Select Worker 17
      │
      ▼
RoutingResponse
      │
      └── workerId = 17
```

The exact fields and constructor should always follow the current `infra-node` version.

Router implementations should not define incompatible local response DTOs.

---

# Worker Selection Validation

The Router must never return an arbitrary Worker ID.

After the routing algorithm chooses a Worker, the selected ID must be validated against the `WorkerCandidate` list contained in the request.

Conceptually:

```text
Routing Algorithm

workerId = 17

      │
      ▼

RoutingRequest.workers

[11, 17, 24]

      │
      ▼

17 exists

      │
      ▼

RoutingResponse
```

If the routing algorithm produces:

```text
workerId = 999
```

but the candidate list contains:

```text
[11, 17, 24]
```

the Router must treat the result as invalid.

It must not return an unknown Worker to Console.

Console should also validate the returned Worker ID against its original Worker candidate list.

Therefore validation occurs at both boundaries:

```text
Router Algorithm
      │
      ▼
Router Validation
      │
      ▼
RoutingResponse
      │
      ▼
Console Validation
      │
      ▼
Worker Invocation
```

---

# No Implicit Fallback

A Router implementation should not silently return:

```text
first Worker

random Worker

lowest-latency Worker
```

when its configured routing algorithm fails unless such fallback behavior is explicitly part of that Router's documented routing policy.

For the reference implementation, routing failures should be reported clearly rather than silently changing routing strategy.

Fallback behavior can be introduced later as an explicit Router policy.

---

# Router Does Not Call Workers

The Router must not perform the following flow:

```text
Console
   │
   ▼
Router
   │
   ▼
Worker
   │
   ▼
AI Runtime
```

Instead:

```text
Console
   │
   │ RoutingRequest
   ▼
Router
   │
   │ RoutingResponse
   ▼
Console
   │
   │ WorkerRequest
   ▼
Worker
   │
   ▼
AI Runtime
```

This keeps routing and inference execution independent.

It also allows Console to maintain control over:

```text
Worker authorization
Execution telemetry
Session affinity
Streaming
Error handling
Request lifecycle
```

without coupling those responsibilities to Router implementations.

---

# Router Does Not Discover Workers

The Router does not query Console databases or infrastructure repositories to discover Workers.

It should not depend on Console domain objects such as:

```text
Team
TeamNode
Node
Worker Entity
WorkerModel Entity
NodeRuntime Entity
```

It should also not depend on Console repositories such as:

```text
TeamNodeRepository
WorkerRepository
NodeRuntimeRepository
```

Instead:

```text
Console Domain
      │
      ▼
WorkerCandidate
      │
      ▼
RoutingRequest
      │
      ▼
Router
```

The Router only understands the common protocol defined by `infra-node`.

---

# Router Implementation

This repository provides five reference Router implementations — `router-spring-ai-example`
(AI-based), `router-static-example` (deterministic, metric-based), `router-jev-example`
(Jev typed-decision API), `router-laya-example` (Laya semantic routing, Python / FastAPI) and
`router-laya-java-example` (the same Laya Router on the JVM, experimental).
See [Modules](#modules) for details on each.

When building a custom Router, use this project as a reference for:

- `infra-node` integration
- Router configuration
- Health endpoint implementation
- Route endpoint implementation
- `RoutingRequest` handling
- `RoutingHints` handling
- `WorkerCandidate` handling
- Worker selection
- Routing result validation
- Authentication
- Error handling

A custom implementation does not need to copy the routing algorithm used by this example.

The important requirement is to follow the **InfraMesh Router contract defined by `infra-node`**.

```text
                     infra-node
                         │
                  Router Contract
                         │
           ┌─────────────┴─────────────┐
           │                           │
           ▼                           ▼

Reference Router                 Custom Router

Rule / AI / Score               Any Algorithm

           │                           │
           └─────────────┬─────────────┘
                         │
                         ▼
                      InfraMesh
```

---

# Authentication

Routers authenticate DIRECT requests from InfraMesh Console with the node API key.

```http
X-Infra-Api-Key: <NODE_API_KEY>
```

The API key is issued and managed through Infra Console. This is the whole mechanism, and it is always on:

- The SDK auto-configures a filter (`NodeApiKeyServletFilter` for servlet applications,
  `NodeApiKeyFilter` for reactive ones). Since `0.1.11` it is fail-closed: every inbound path needs the key - the Router's
  own `POST /api/v1/route`, `GET /api/v1/health`, `POST /api/v1/route/cancel` and any other path - unless listed in
  `inframesh.node.public-paths` (`infra.node.public-paths`), which can never open `/api/**`. (Up to `0.1.10` only `/api/v1`
  paths were checked.)
- The key is configured as `inframesh.node.api-key` (alias `infra.node.api-key`, see the SDK README) and must be a UUID.
  The example `application.yml` files commit no key: they read `INFRA_NODE_API_KEY` (`INFRA_NODE_API_KEY=...` in the run commands
  above). Unset, no key is configured and every request is rejected with `401`.
- A request whose `X-Infra-Api-Key` header is missing or does not equal the configured key
  exactly is rejected with `401` and an empty body.

```yaml
infra:
  node:
    api-key: ${INFRA_NODE_API_KEY:}
```

There is no authentication mode setting and no SDK switch to disable the filter.

**Do not commit node secrets to the examples.** A Node API key, `nodeId` or `credential` in a committed `application*.yml`, README
or script is public: use an environment placeholder with an empty default (`${INFRA_NODE_API_KEY:}`, `${INFRAMESH_NODE_ID:}`,
`${INFRAMESH_NODE_CREDENTIAL:}`), and if a real value was ever committed, revoke it in the Console that issued it (Git history keeps it).

OUTBOUND connections do not use the API key: the node authenticates to Console with its
`nodeId` and `credential` during the WebSocket handshake (see [Connection Mode](#connection-mode)).

Custom Router implementations should reuse the authentication support provided by `infra-node` instead of defining incompatible authentication protocols.

---

# Connection Mode

A Router uses the same connection model and the same `inframesh.node.*` configuration as a Worker. Both modes coexist; OUTBOUND does not replace DIRECT.

```text
DIRECT (default)

Console ──HTTP──▶ Router          POST /api/v1/route


OUTBOUND

Console
   ▲
   │ Persistent WebSocket
   │
infra-node Connection SDK
   │
Router
```

Responsibilities are split between the two projects:

```text
infra-node    Common SDK + Connection Infrastructure
              (WebSocket client, authentication header, heartbeat, reconnect,
               backoff / jitter, lifecycle, graceful shutdown, NodeEnvelope transport)

infra-router  Router Reference Implementation + Routing Decision
              (Router REQUEST handler, RoutingRequest analysis, RoutingResponse)
```

A Router implementer does **not** write a WebSocket client, heartbeat, reconnect, authentication header, or lifecycle code — adding `infra-node` is enough. There is no Router-specific connection module.

OUTBOUND is opt-in. The connection is auto-configured by `infra-node` only when `connection-mode` is `OUTBOUND`; every example module ships it as an `outbound` Spring profile (`src/main/resources/application-outbound.yml`):

```yaml
inframesh:
  node:
    connection-mode: OUTBOUND
    console-url: ${INFRAMESH_CONSOLE_URL}
    node-id: ${INFRAMESH_NODE_ID}
    credential: ${INFRAMESH_NODE_CREDENTIAL}
```

```bash
INFRAMESH_CONSOLE_URL=https://console.example.com \
INFRAMESH_NODE_ID=<uuid> \
INFRAMESH_NODE_CREDENTIAL=<credential> \
./gradlew --include-build ../infra-node :router-static-example:bootRun --args='--spring.profiles.active=outbound'
```

Each example registers one Router REQUEST handler that reuses the **same** `RouterService` as DIRECT's `POST /api/v1/route` — only the transport differs:

```java
@Bean
public NodeRequestHandler<RoutingRequest, RoutingResponse> outboundRequestHandler(RouterService routerService) {
    return NodeRequestHandler.of(RoutingRequest.class, routerService::route);
}
```

```text
Console
   │ NodeEnvelope REQUEST (payload: RoutingRequest, requestId)
   ▼
Persistent WebSocket
   │
   ▼
infra-node Connection SDK
   │
   ▼
Router REQUEST Handler
   │
   ▼
RouterService.route        (existing routing decision)
   │
   ▼
infra-node Connection SDK
   │ NodeEnvelope RESPONSE (payload: RoutingResponse, same requestId) — or ERROR
   ▼
Console
```

> **Current status.** Both sides are implemented: an OUTBOUND Router authenticates, connects, heartbeats and reconnects through `infra-node`, and answers a `RoutingRequest` REQUEST with a `RoutingResponse` RESPONSE. For the `AI_ROUTER` strategy, Console (`AiRouterRoutingHandler`) sends that REQUEST over the outbound connection to an OUTBOUND Router, or calls a DIRECT Router over HTTP - the routing contract is the same. Limits that still apply:
>
> - An OUTBOUND Router is a candidate only while it is enabled, its runtime is online (a HEALTH was received) and its connection is open on the Console - connected is not healthy.
> - Console validates the returned `workerId` against the candidates it sent (and against `privateData`) exactly as for DIRECT.
> - A response schema is sent only to a Router whose connection declares `ROUTING_RESPONSE_SCHEMA_SENSITIVITY`; otherwise an `AUTO` + JSON schema request gets LOCAL-only candidates and no schema.
> - When Console stops waiting (timeout / interrupt) it sends `CANCEL` on that connection; `DIRECT_ROUTE_CANCEL` is the DIRECT-only equivalent. Routers have no streaming.
> - Transport failures are reported with `ROUTER_*` error codes, not `WORKER_*`.

---

# Stateless Design

Router implementations should remain stateless whenever possible.

```text
                     Infra Console
                          │
              ┌───────────┼───────────┐
              ▼           ▼           ▼
           Router 1    Router 2    Router 3
              │           │           │
              └───────────┼───────────┘
                          │
                          ▼
                  Routing Decisions
```

A routing request should contain the information necessary to make the routing decision.

The Router should not require a local copy of Console infrastructure state.

This enables:

```text
Independent deployment
Horizontal scaling
Simple failover
Replaceable Router implementations
Stateless Router instances
```

Persistent infrastructure state remains managed by InfraMesh Console.

---

# Extensibility

Organizations are free to customize Router behavior.

Possible implementations include:

- AI-based Worker selection
- Rule-based routing
- Score-based routing
- Least-latency routing
- Least-busy routing
- Model-specific routing
- Provider-specific routing
- Hardware-aware routing
- GPU-aware routing
- VRAM-aware routing
- Cost-aware routing
- Tool-capability routing
- Organization-specific routing
- Hybrid routing strategies

For example:

```text
                    RoutingRequest
                          │
                          ▼
                     Custom Router
                          │
        ┌─────────────────┼─────────────────┐
        │                 │                 │
        ▼                 ▼                 ▼
     Rules              Scores             AI
        │                 │                 │
        └─────────────────┼─────────────────┘
                          │
                          ▼
                   Selected Worker
```

InfraMesh defines the communication contract.

The internal algorithm used to select a Worker remains implementation-specific.

## DIRECT route cancel

All four Java examples declare `DIRECT_ROUTE_CANCEL` (`infra.node.capabilities` in `application.yml`; infra-node `0.1.12`). The SDK
tracks each DIRECT route call carrying Console's `X-Infra-Route-Call-Id` and serves `POST /api/v1/route/cancel` behind the node API
key, which interrupts the thread running that call - no Router code is involved, the route handlers stay plain synchronous
controllers. A cancel is a signal to the handler only; what actually stops differs per example:

| Example | When interrupted | AI runtime |
|---|---|---|
| `router-spring-ai-example` | the `ChatModel` call fails and the handler ends (`502`) right away (measured: within ~10 ms) | the aborted HTTP call stops the Ollama generation (Ollama `stop: cancel task`). This needs Ollama request bodies sent with `Content-Length`, which the example configures (`bufferedRequestBodies`): with the default chunked body Ollama (Go `net/http`) did not notice the closed connection and kept generating until done (measured 3.4-4.1 s before the fix; with it, a 2 s DIRECT deadline ended the Ollama call at 2 s - measured with Ollama 0.40.22 / `gemma4:e4b`, not every version or runtime) |
| `router-jev-example` | `WebClient.block()` gives up and cancels the HTTP call to the Jev API | whether Jev stops server-side is not verified |
| `router-laya-java-example` | a call waiting for the serialized Laya engine gives up without running `predict`; the optional Ollama sensitivity judge (JDK `HttpClient`) gives up and answers `UNKNOWN` | a `predict` already running is in-process ONNX work and finishes; a running judge request is not verified to stop in Ollama |
| `router-static-example` | nothing to interrupt (in-memory scoring, milliseconds) | none |

`router-laya-example` (Python) does not declare the capability: Console sends it neither the header nor the cancel, and its contract
is unchanged. When an example declares other capabilities (e.g. `ROUTING_RESPONSE_SCHEMA_SENSITIVITY`), keep `DIRECT_ROUTE_CANCEL` in
the same list - setting `infra.node.capabilities` replaces it.

## Request deadline (DIRECT)

Console (with infra-node `0.1.15`, not yet on Maven Central) sends `RoutingRequest.timeoutMillis`: the remaining time budget of the
whole client request, computed right before the routing call. Over OUTBOUND the SDK enforces it. It does not own the DIRECT
`/api/v1/route` endpoint, so the four Java examples apply it in their route controller (`DirectRequestDeadline` - only there, so an
OUTBOUND request is never bounded twice):

| `timeoutMillis` | Behaviour |
|---|---|
| absent | as before (an older Console) |
| `0` or negative | already expired: `504`, no routing |
| positive | the budget, measured from the controller, bounds the routing; when it runs out the handler thread is interrupted (as by `DIRECT_ROUTE_CANCEL`) and the answer is `504` - whatever the routing still returned |

The Router's own timeouts stay (the shorter limit wins), and the budget is never reset. An expired request selects no Worker: there
is no fallback and no retry, and the candidates, capabilities and data routing policy checks are untouched. What the interrupt stops
is the table above (verified for `router-jev-example` against a stub Jev API: its HTTP call is closed at the budget). No new error
code: Console reads DIRECT Router errors by status, and an answer that arrives after Console's own wait is classified as Console's
timeout. `router-laya-example` (Python) refuses an already expired request (`0` or negative → `504`) and applies a positive budget to the wait for its predict lock (`504` without predict when it runs out); it does not interrupt a predict that has started.

---

# Getting Started

Start by adding the `infra-node` dependency to the Router project.

```gradle
dependencies {
    implementation 'io.github.inframeshai:inframesh-node:0.1.14'
}
```

Then use one of the example implementations in this repository as a reference — see
[Modules](#modules) above for `router-spring-ai-example` (AI-based), `router-static-example`
(deterministic, metric-based), `router-jev-example` (Jev typed-decision API), and
`router-laya-example` (Laya semantic routing — a Python service that implements the same
HTTP contract without the Java SDK).

At minimum, a Router should:

1. Integrate `infra-node`.
2. Provide the Router health endpoint.
3. Provide `POST /api/v1/route`.
4. Accept the latest `RoutingRequest`.
5. Read the provided `WorkerCandidate` list.
6. Process relevant `RoutingHints`.
7. Analyze request information when needed.
8. Select one Worker from the supplied candidates.
9. Validate that the selected Worker belongs to the supplied candidate list.
10. Return the result using `RoutingResponse`.

The Router does not need to:

```text
Discover Workers from Console

Connect to the Console database

Invoke Workers

Proxy inference responses

Implement routing streaming
```

---

# Example Routing Algorithm

A simple deterministic Router could implement the following algorithm:

```text
RoutingRequest
      │
      ▼
WorkerCandidates
      │
      ▼
Apply Required Constraints
      │
      ▼
Eligible Workers
      │
      ▼
Apply Preferred Model / Provider
      │
      ▼
Compare Runtime State
      │
      ├── Queue
      ├── Active Requests
      ├── Latency
      ├── Throughput
      ├── CPU
      ├── Memory
      ├── GPU
      └── VRAM
      │
      ▼
Select Worker
      │
      ▼
Validate workerId
      │
      ▼
RoutingResponse
```

An AI-based implementation could replace or supplement the scoring phase without changing the external Router protocol.

---

# Design Goals

Infra Router follows several core principles:

- **Routing First** — The Router decides where inference should execute.
- **No Inference Execution** — Final inference is always performed by Workers.
- **No Worker Invocation** — The Router returns a routing decision rather than invoking the Worker.
- **Protocol First** — Router implementations follow the `infra-node` contract.
- **Candidate Based** — Router selects only from Worker candidates provided by Console.
- **Implementation Neutral** — AI, rules, scoring, ML, or custom logic may be used.
- **Vendor Neutral** — Routing is not tied to a specific model or provider.
- **Extensible** — Organizations can implement their own routing logic.
- **Stateless** — Router instances should not depend on local persistent infrastructure state.
- **Independent Deployment** — Routers can be deployed separately from Console and Workers.
- **Horizontally Scalable** — Multiple Router instances can operate concurrently.

---

# Component Responsibilities

The responsibilities of each InfraMesh component should remain clearly separated.

```text
Console
────────────────────────────────
Infrastructure management
Organization / Team management
Node management
Worker health management
Worker availability filtering
Worker candidate generation
Router invocation
Routing result validation
Worker invocation
Streaming orchestration


Router
────────────────────────────────
RoutingRequest analysis
RoutingHints analysis
WorkerCandidate analysis
Custom routing algorithm
Worker selection
Selection validation
RoutingResponse generation


Worker
────────────────────────────────
Inference execution
Runtime integration
Model execution
Invoke handling
Streaming handling


infra-node
────────────────────────────────
Common SDK
Protocol DTOs
Router contracts
Worker contracts
Health contracts
Authentication integration
Node integration specifications
Outbound Connection SDK
  (WebSocket client, heartbeat, reconnect,
   lifecycle, NodeEnvelope transport)
```

This separation should remain consistent even for custom Router implementations.

---

# Related Projects

| Project | Description |
|---|---|
| `infra-console` | InfraMesh control plane, infrastructure management, routing orchestration, and Worker invocation |
| `infra-node` | Core SDK and common integration contracts for Router and Worker nodes |
| `infra-router` | Reference implementation for building custom Router nodes |

---

# Status

`infra-router` is currently under active development.

Router contracts, DTOs, configuration properties, and reference implementations may evolve as InfraMesh develops.

When the Router contract changes, the corresponding `infra-node` version should be treated as the source of truth.

---

# Security

To report a vulnerability, see [SECURITY.md](SECURITY.md). Do not open public issues with vulnerability details.

---

# License

Apache License 2.0
