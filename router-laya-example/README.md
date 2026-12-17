# router-laya-example

> InfraMesh Router reference implementation that uses [Laya](https://pypi.org/project/laya/) to judge request complexity.

`router-laya-example` is a complete, standalone InfraMesh Router. It speaks the same
`infra-node` Router protocol as the Java examples in this repository
(`router-static-example`, `router-spring-ai-example`, `router-jev-example`), so Console
registers and calls it exactly like any other Router — it does not need to know this one is
written in Python.

Laya is a Python library, so this example is a **Python + FastAPI service**, not a Gradle
subproject. It is not included in `settings.gradle` and the root Gradle build ignores it.

A JVM version of this Router, built on laya-java (the ONNX port of Laya, not yet on Maven
Central), lives in [`router-laya-java-example`](../router-laya-java-example) as an
experimental Gradle module. This Python example remains the reference until laya-java is
released.

## Architecture

```text
InfraMesh Console
        │ RoutingRequest (+ WorkerCandidates)
        ▼
router-laya-example  (FastAPI)
        │
        ├── DataRoutingGuard privateData + dataRoutingPolicy → LOCAL-only or not
        ├── WorkerSelector   RoutingHints hard filters / soft preference
        ├── PromptBuilder    RoutingRequest.messages → Laya input text
        ├── LayaRouter       Laya Choice → WorkerTier (small / medium / powerful)
        └── WorkerSelector   capability tier + Load Score → one Worker
        │
        ▼ RoutingResponse { workerId }
InfraMesh Console ──▶ Worker ──▶ Inference
```

Responsibilities are deliberately split:

| Component | Decides |
|---|---|
| Laya (`app/laya_router.py`) | What the request *means*: its complexity tier. Nothing else. |
| `WorkerSelector` (`app/worker_selector.py`) | Which Worker: capability tier from configuration, then real-time load. |
| Console / Worker | Everything else. This Router never runs inference, streams, proxies, calls a Worker, polls Worker health, or handles session affinity. |

Laya is asked one Choice question — *"Which worker class is most appropriate for this
request?"* — with `small` / `medium` / `powerful` as options. By default the Router routes to
the returned `choice`, the most probable tier. With `confidence-threshold` set, it uses the
`probabilities` to escalate an ambiguous answer: it routes to the lowest tier whose cumulative
probability (that tier plus every tier below it) reaches the threshold, never below `choice`.
With `0.8`, `0.05 / 0.90 / 0.05` stays `medium`, while `0.30 / 0.36 / 0.34` goes to `powerful`.
The current checkpoint warns that its temperatures are uncalibrated, so these probabilities
rank the tiers but are not true likelihoods: tune the threshold against real traffic.
`confidence` itself is **not** used, and `probabilities` are logged at `DEBUG` only. Worker
runtime metrics are never handed to Laya.

Laya does **not** judge whether the request content is sensitive. That was tried and removed:
Laya classifies what a text is *about*, not whether it holds an actual secret value, so it
flagged ordinary questions that merely mention passwords and missed a message carrying a real
national ID and phone number. Sensitive data is kept off external providers by the
`privateData` hint and the data routing policy below - see "Sensitive data detection" in the
root README for the measurements. Among the eligible Workers, one that is not LOCAL-only gets
`external-penalty` (default `0.1`) added to its Load Score, as in `router-static-example`.

**Data routing policy.** Console sends the Team's `dataRoutingPolicy` (`AUTO` /
`INTERNAL_ONLY` / `EXTERNAL_ALLOWED`, missing = `AUTO`). `privateData` and `INTERNAL_ONLY`
restrict the candidates to LOCAL-only Workers; `EXTERNAL_ALLOWED` does not; `AUTO` restricts
them unless a sensitivity checker judged the request not sensitive. This Router ships no checker
(pass one to `create_app(sensitivity_checker=...)`; it must run locally), so **AUTO - and a
request without the field - currently behaves like INTERNAL_ONLY**, and a checker failure or an
uncertain verdict does too. There is no fallback to an external Worker: no LOCAL-only Worker
left → `422` with `PRIVATE_DATA_NO_LOCAL_WORKER`, `INTERNAL_ONLY_NO_LOCAL_WORKER`,
`SENSITIVE_DATA_NO_LOCAL_WORKER` or `SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER`. Laya's tier and the
selection below are unchanged; they run on what is left. Policy code: `app/data_routing.py`. See
"Data routing policy" in the root README.

### Worker selection

1. **RoutingHints**, same policy as the other examples: `requiredProvider`, `gpuRequired`
   and the LOCAL-only requirement (`privateData` / `dataRoutingPolicy`) are hard filters
   (`422` when no candidate remains); `preferredModel` is a soft preference.
2. **Capability tier.** Each model name is mapped to a tier by the explicit entries in
   `application.yml` (no model name is hardcoded); a Worker's tier is the highest tier among
   its models. `powerful > medium > small`, and a more capable Worker can serve a lower
   request. Among capable Workers, the **closest** tier is used, so a `small` request does
   not occupy a `powerful` Worker while a `small` one is available.
3. **Tier fallback**, when no Worker is capable enough:
   `FALLBACK` (default) uses the highest tier that is available and logs a `WARN`;
   `STRICT` fails with `422`.
4. **Load Score** within the chosen tier: the same weighted score as
   `router-static-example` (`currentRequestCount`, `queueSize`, `averageLatency`,
   `gpuUsage`, `vramUsage`; missing metrics excluded with their weight redistributed;
   deterministic tie-break ending in lowest `workerId`). Lowest score wins.

## Requirements

- Python 3.12 on Linux x86_64 or aarch64 (glibc 2.28+), CPU only - the Docker image is the supported runtime.
  Other systems (e.g. macOS) work for development, without the dependency lock (see Installation).
- ~846MB of disk for the English Laya checkpoint (+ ~680MB for the multilingual one, loaded for
  non-English or ambiguous prompts), downloaded from Hugging Face on first use
- Network access to Hugging Face on first start (not needed once cached)

## Installation

```bash
cd router-laya-example

python3 -m venv .venv
source .venv/bin/activate

python -m pip install --upgrade pip

# Linux x86_64 / aarch64: the hash-locked install, the same as the Docker image
python -m pip install --require-hashes --only-binary :all: -r requirements.txt

# Other systems (e.g. macOS), for development only: the direct pins, no lock (torch from PyPI)
sed -e 's/ ;.*//' -e '/^torch @/d' requirements.in | python -m pip install -r /dev/stdin
```

`requirements.txt` only lists packages for Linux x86_64 / aarch64, so on other systems it
installs nothing - use the second command there.

### Dependency lock

`requirements.in` holds the direct dependencies; `requirements.txt` is generated from it with
[uv](https://docs.astral.sh/uv/) and pins every package, direct and transitive, by version and
SHA-256 for Python 3.12 on Linux x86_64 / aarch64 (one file for both).

- torch is the CPU-only wheel from `download.pytorch.org/whl/cpu`, referenced by its URL and the
  SHA-256 that index publishes. No CUDA / NVIDIA packages are installed.
- Every other package comes from PyPI. There is no `--extra-index-url`, so pip never looks for a
  general package on the PyTorch index; `--require-hashes` refuses any file not in the lock.
- `--only-binary :all:` - nothing is built from source at install time.

After editing `requirements.in` (e.g. a version bump), regenerate. Versions already in
`requirements.txt` are kept unless you change them in `requirements.in` or pass `--upgrade-package`:

```bash
uv pip compile requirements.in -o requirements.txt --universal --python-version 3.12 \
  --generate-hashes --only-binary :all: --index-url https://pypi.org/simple
```

To move torch, replace both `torch @` URLs and their `#sha256=` with the new wheels from
`https://download.pytorch.org/whl/cpu/torch/` (cp312, `manylinux_2_28_x86_64` / `_aarch64`).

## Local Run

```bash
INFRA_NODE_API_KEY=<NODE_API_KEY> \
uvicorn app.main:app --host 0.0.0.0 --port 8093
```

It listens on port `8093` (the Java examples use `8090`–`8092` and `8094`).

Run the tests (Laya is mocked; no checkpoint is needed):

```bash
python -m pytest
```

## Docker Run

```bash
cd router-laya-example

docker build -t inframesh-router-laya .

docker run --rm -p 8093:8093 \
  -e INFRA_NODE_API_KEY=<NODE_API_KEY> \
  inframesh-router-laya
```

The base image is pinned by its multi-arch index digest (`FROM python:3.12-slim@sha256:...`), so the
same build resolves on linux/amd64 and linux/arm64. To pick up a newer base, run
`docker buildx imagetools inspect python:3.12-slim`, copy the top-level `Digest` into the `FROM` line
and rebuild.

The checkpoint is not baked into the image; it is downloaded when the container starts. To
keep it across runs, mount the cache directory:

```bash
docker run --rm -p 8093:8093 \
  -e INFRA_NODE_API_KEY=<NODE_API_KEY> \
  -v laya-cache:/home/app/.cache \
  inframesh-router-laya
```

### Checkpoint integrity

The image sets two environment variables that the `laya` package itself reads:

| Variable | Image value | Effect |
|---|---|---|
| `LAYA_REVISION` | `reviewed` | Downloads the commit laya 0.4.13 ships as reviewed for `convaiinnovations/laya` (`55cf4c4ebb4ebe31b2550e8bdf3bd21b99753851`), not the Hub's moving default branch. |
| `LAYA_SHA256_DIGESTS` | `{"english": {...}, "multilingual": {...}}` | Before loading a checkpoint, laya hashes its files and refuses to load on a mismatch, so startup (or the first request that needs the multilingual checkpoint) fails. |

- The digests are Hugging Face's published LFS SHA-256 for that commit: `model.safetensors` of each
  checkpoint and the multilingual `tokenizer/tokenizer.json`. The other files laya downloads
  (`rl_agent_config.json`, `encoder/config.json`, `tokenizer/tokenizer_config.json`, the English
  `tokenizer/tokenizer.json`) are regular Git files, fixed by the pinned commit rather than by a SHA-256.
- Weights are read with `safetensors` only - no pickle / `torch.load`, no `trust_remote_code`.
- Only `english` and `multilingual` are listed: this example never loads `typed-decisions`
  (laya would load it unverified if it did).
- A cache volume filled before this pin keeps working online: the files are the same, so the Hub
  client links them to the pinned commit without downloading again. Offline
  (`HF_HUB_OFFLINE=1`), a cache must already contain that commit.
- Both are overridable with `-e`. Setting `LAYA_REVISION` to another commit needs matching
  digests; an empty `LAYA_SHA256_DIGESTS` turns verification off. Do neither without reviewing
  the new checkpoint.

## Configuration

Environment variables:

| Variable | Default | Notes |
|---|---|---|
| `INFRA_NODE_API_KEY` | *(unset)* | Node API key issued by Infra Console. Must be a UUID, as in `infra-node` (`infra.node.api-key`). Required while security is enabled. Never commit a real key. |
| `SECURITY_ENABLED` | from `application.yml` (`true`) | `true` or `false`. Overrides `security.enabled`. |
| `ROUTER_LAYA_FALLBACK_POLICY` | from `application.yml` | `STRICT` or `FALLBACK`. |
| `ROUTER_CONFIG` | `./application.yml` | Path to the configuration file. |
| `LOG_LEVEL` | `INFO` | `DEBUG` additionally logs Laya's `probabilities`. |

`application.yml`:

```yaml
security:
  enabled: true                  # /api/v1/* requires X-Infra-Api-Key

router:
  laya:
    # confidence-threshold: 0.8  # unset: route to Laya's choice; env ROUTER_LAYA_CONFIDENCE_THRESHOLD
    external-penalty: 0.1        # added to the score of a Worker that is not LOCAL-only
    fallback-policy: FALLBACK
    default-tier: small          # models matching no rule / Workers with no models
    model-capabilities:          # first matching rule wins, case-insensitive
      - pattern: "gemma3:4b"
        tier: small
      - pattern: "qwen3:8b"
        tier: medium
      - pattern: "qwen3:32b"
        tier: powerful
    weights:                     # must sum to 1.0
      request-count: 0.30
      queue-size: 0.25
      latency: 0.20
      gpu-usage: 0.15
      vram-usage: 0.10
```

### Security

Authentication is never switched off implicitly:

| `security.enabled` | `INFRA_NODE_API_KEY` | Result |
|---|---|---|
| `true` (default) | set | `/api/v1/*` requires `X-Infra-Api-Key`. |
| `true` (default) | missing / blank / not a UUID | **Startup fails** with a configuration error. |
| `false` | *(ignored)* | `/api/v1/*` is not authenticated; a `WARN` is logged at startup. |

Disable it only in a trusted development environment, and only explicitly:

```bash
SECURITY_ENABLED=false uvicorn app.main:app --port 8093
```

What is checked is the `infra-node` `0.1.1` contract the Java examples get from the SDK:
the `X-Infra-Api-Key` header, every path under `/api/v1`, an exact match against the UUID
key, and `401` with an empty body otherwise.

`security.enabled` is **not** part of that contract. It is a setting of this Python example
only — `infra-node` has no authentication mode and no switch to disable its filter — and
Console neither knows about it nor sends anything for it.

### Model capability mapping

Map each model your Workers serve to a tier **explicitly**. How capable a model is depends
on the model, not on its parameter count, so there is no built-in size-based rule and the
shipped entries only illustrate the format — replace them with your own fleet. A model that
is not listed gets `default-tier`.

`pattern` is matched case-insensitively against `ModelInfo.modelName` and may contain glob
wildcards (for example `my-finetune-*`) when you have assessed a whole model family.

## API Contract

Identical to the Java Router examples. `infra-node` (its DTOs and
[`docs/wire-protocol.md`](https://github.com/InfraMeshLabs/infra-node/blob/dev/docs/wire-protocol.md)) remains the source of truth; this
service has no dependency on the Java artifact, so `app/models.py` is maintained by hand. It models
the fields this Router reads, not every DTO field - last checked against the `0.1.15` contract
(local, unpublished; `0.1.14` is the published one):

- **Read**: `RoutingRequest.{sessionId, messages, options, routing, tools, toolChoice, workers,
  dataRoutingPolicy, timeoutMillis}`, all `RoutingHints` fields (only `privateData` changes the decision),
  `WorkerCandidate.{workerId, models, metrics, usage}`, `ModelInfo.{provider, modelName, executionLocation}`.
- **Accepted and ignored** (unknown properties are ignored, so a newer Console does not break this
  Router): `RoutingRequest.{teamUuid, memberUuid, responseFormat}` and `WorkerCandidate.nodeId`.
  `responseFormat` is only sent to Routers that declare `ROUTING_RESPONSE_SCHEMA_SENSITIVITY`, which
  this one does not.
- **Strict**: `dataRoutingPolicy` - missing / `null` is `AUTO`, an unknown value is `400`.
- **Request deadline**: `timeoutMillis` missing / `null` routes as before; `0` or negative (already expired) is refused with
  `504` before any routing work - after authentication and request validation, without a Worker and without fallback, the
  same answer as the Java Router examples. A non-integer value is `400`. A positive budget, measured from the route handler,
  bounds the wait for the Laya predict lock: a request whose budget runs out while it waits (or right when it gets the lock)
  is answered `504` without running predict. A predict that has started is **not** interrupted and returns its result even
  if the budget runs out meanwhile (see Known Limitations).
  `workerId` is required on every candidate.
- **Fail-closed locality**: only `executionLocation: "LOCAL"` counts as local; `null` or an unknown
  value is not local. A missing metric is left out of the score, never read as `0`.
- **No interactive API docs**: `/docs`, `/redoc` and `/openapi.json` are not served (they sat outside the `/api/v1` API key check; the Java Router examples have none either). This section is the contract.
- **Health** reports `status`, `system` and `runtime` and declares **no** `capabilities` (so no
  `capabilityRevision`): Console then sends this Router neither the route cancel nor `/api/v2/route`.
  Capability revision `2` is about Worker tool features and does not apply to a Router.

A refusal for a policy reason adds a `code` to the error body, the same code the Java Routers
send: `PRIVATE_DATA_NO_LOCAL_WORKER`, `INTERNAL_ONLY_NO_LOCAL_WORKER`,
`SENSITIVE_DATA_NO_LOCAL_WORKER`, `SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER` (no LOCAL-only Worker
for the reason the code names). See "Error codes for refused requests" in the root README.

Laya-specific data (tier, probabilities, scores) is internal and never appears in a request
or response.

| | |
|---|---|
| Routing | `POST /api/v1/route` — `RoutingRequest` → `RoutingResponse` |
| Health | `GET /api/v1/health` — `NodeHealthResponse` |
| Authentication | `X-Infra-Api-Key: <NODE_API_KEY>` on every `/api/v1/*` request; missing or wrong key → `401` with an empty body (see [Security](#security)) |

```bash
curl -s localhost:8093/api/v1/route \
  -H 'X-Infra-Api-Key: <NODE_API_KEY>' -H 'Content-Type: application/json' \
  -d '{
        "sessionId": "session-1",
        "messages": [{"role": "USER", "content": "What is 1 + 1?"}],
        "workers": [
          {"workerId": 1, "models": [{"modelName": "gemma3:4b", "executionLocation": "LOCAL"}], "queueSize": 0},
          {"workerId": 2, "models": [{"modelName": "qwen3:8b", "executionLocation": "LOCAL"}], "queueSize": 0}
        ]
      }'
# {"workerId":1}
```

`RoutingResponse` carries `workerId` only. No Laya-specific field (tier, probabilities) is
ever added to it.

Errors:

| Status | When |
|---|---|
| `400` | Malformed `RoutingRequest`; an unknown `dataRoutingPolicy` is named in the message. |
| `401` | Missing or wrong `X-Infra-Api-Key`. |
| `422` | No worker candidates; a hard `RoutingHints` constraint or the LOCAL-only requirement leaves no candidate (with a `code`, above); no message content to route on; `STRICT` policy and no Worker of a sufficient tier. |
| `502` | The Laya call failed or returned a choice that was not offered. As in `router-spring-ai-example`, an AI failure is reported, not silently replaced by another algorithm. |

Error bodies use the Spring Boot shape (`timestamp`, `status`, `error`, `message`, `path`).

Health follows `NodeHealthResponse` (`status`, `system.cpu`, `system.memory`,
`system.gpus`, `runtime.activeRequests`) with no extra fields. `status` is `UP` once the
Laya model is loaded.

### Logging

One structured line per routing decision. The user's prompt is never logged.

```json
{"event": "routing_decision", "sessionId": "session-1", "layaTier": "small", "candidateWorkerCount": 2, "selectedWorkerId": 1, "layaLatencyMs": 19.21, "workerSelectionLatencyMs": 0.02, "totalRoutingLatencyMs": 19.24}
```

`layaLatencyMs` includes time spent waiting for the predict lock (see below).

## Warm-up

```text
Application start → Laya Router created → warm-up predict("Hello") → model loaded → READY
```

Laya loads its model lazily on the first `predict()` (about 2.5s once the checkpoint is
cached, longer when it must be downloaded). The FastAPI `lifespan` handler creates the
single Laya `Router` and runs one warm-up predict before the server accepts any request, so
no routing request pays that cost. If warm-up fails, startup fails. After warm-up a predict
takes roughly 20–45ms on the development machine.

The Laya `Router` is created once per process and reused for every request.

## Known Limitations

- **Predict is serialized.** Concurrent `predict()` on one Laya instance has not been
  verified as safe, so calls go through a lock. Throughput is one predict at a time per
  process; under concurrency requests queue (8 simultaneous requests finished in ~150ms
  locally). Scale with more processes/replicas — each loads its own copy of the model.
- **Probabilities are uncalibrated.** The checkpoint's calibration is flagged as invalid, so
  `confidence` is unused and `confidence-threshold` has to be tuned by observation, not read
  as a real likelihood. Unset, routing follows `choice` alone, however close the probabilities are.
- **Only the last user message** is judged. Multi-turn context is a `PromptBuilder` change.
- **Tier mapping is by model name** and has to be maintained by hand in
  `application.yml`; `WorkerCandidate` carries no capability field.
- **`requiredCapabilities` and `minimumVramBytes` are not enforced**, as in the other
  examples — `WorkerCandidate` has nothing to check them against.
- **No cancel; a running predict is not bounded.** The budget only bounds the wait for the predict lock. A request whose budget
  runs out during its predict still finishes it; Console has stopped waiting by then (its own Router timeout / request
  deadline). Python cannot stop a running thread and Laya's ONNX predict cannot be interrupted. This Router declares no
  `DIRECT_ROUTE_CANCEL`, so Console sends it no cancel.
- **DIRECT mode only.** The OUTBOUND WebSocket connection is provided by the Java
  `infra-node` SDK and is not implemented here.
- **Health GPU info** is reported for NVIDIA (`nvidia-smi`) only; other hosts report no GPUs.
- **Runtime checkpoint download** (~846MB, + ~680MB multilingual) happens on first use unless a
  cache volume is mounted. It is pinned and verified (see Checkpoint integrity).
