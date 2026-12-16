# router-laya-java-example

> **Experimental.** InfraMesh Router that judges request complexity with
> [laya-java](https://github.com/NandhaKishorM/laya/tree/main/laya-java), the JVM port of Laya.

This is the Java / Spring Boot counterpart of the Python
[`router-laya-example`](../router-laya-example). Same policy, same configuration keys, same
Laya question — but no Python at run time: Laya runs in-process through ONNX Runtime.

laya-java is **`0.1.0-SNAPSHOT` and not on Maven Central yet**, which is why this module is
marked experimental: it builds against a locally installed snapshot (see
[Building laya-java](#building-laya-java)). The Python example stays the reference until
laya-java is released.

## Architecture

```text
InfraMesh Console
        │ RoutingRequest (+ WorkerCandidates)
        ▼
router-laya-java-example  (Spring Boot, port 8094)
        │
        ├── DataRoutingGuard     privateData + dataRoutingPolicy → LOCAL-only or not
        ├── WorkerSelector       RoutingHints hard filters / soft preference
        ├── PromptBuilder        RoutingRequest.messages → last user message
        ├── LayaTierClassifier   laya-java Router → Choice → WorkerTier (small / medium / powerful)
        └── WorkerSelector       capability tier + Load Score → one Worker
        │
        ▼ RoutingResponse { workerId }
```

| Component | Decides |
|---|---|
| `LayaTierClassifier` | What the request *means*: its complexity tier. Nothing else. |
| `WorkerSelector` | Which Worker: capability tier from configuration, then real-time load. |
| Console / Worker | Everything else. |

Laya is asked one Choice question — *"Which worker class is most appropriate for this
request?"* — with `small` / `medium` / `powerful` as options. By default the Router routes to
`choice`, the most probable tier. With `confidence-threshold` set, it uses the `probabilities`
to escalate an ambiguous answer: it routes to the lowest tier whose cumulative probability (that
tier plus every tier below it) reaches the threshold, never below `choice`. With `0.8`,
`0.05 / 0.90 / 0.05` stays `medium`, while `0.30 / 0.36 / 0.34` goes to `powerful`. The
checkpoints ship uncalibrated temperatures, so these probabilities rank the tiers but are not
true likelihoods: tune the threshold against real traffic. `confidence` itself is not used, and
`probabilities` are logged at `DEBUG` only.

Laya does **not** judge whether the request content is sensitive. That was tried and removed:
Laya classifies what a text is *about*, not whether it holds an actual secret value, so it
flagged ordinary questions that merely mention passwords and missed a message carrying a real
national ID and phone number. Sensitive data is kept off external providers by the
`privateData` hint and the data routing policy below - see "Sensitive data detection" in the
root README for the measurements. Among the eligible Workers, one that is not LOCAL-only gets
`external-penalty` (default `0.1`) added to its Load Score, as in `router-static-example`. A
Laya failure is reported as `502` — Laya is local, so there is no transient remote failure to
fall back from.

**Data routing policy.** Console sends the Team's `dataRoutingPolicy` (`AUTO` /
`INTERNAL_ONLY` / `EXTERNAL_ALLOWED`, missing = `AUTO`). `privateData` and `INTERNAL_ONLY`
restrict the candidates to LOCAL-only Workers; `EXTERNAL_ALLOWED` does not; `AUTO` restricts
them unless a sensitivity checker judged the request not sensitive. There is no fallback to an external Worker: no LOCAL-only
Worker left → `422` with `PRIVATE_DATA_NO_LOCAL_WORKER`, `INTERNAL_ONLY_NO_LOCAL_WORKER`, `SENSITIVE_DATA_NO_LOCAL_WORKER` or
`SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER`. Laya's tier and the
selection below are unchanged; they run on what is left. Policy code: `koboolean.layarouter.policy`. Needs infra-node `0.1.6` or later. See
"Data routing policy" in the root README.

**AUTO sensitivity checker (opt-in, `router.sensitivity.*`).** Off by default: every `AUTO` request (and one without the field) is
`UNKNOWN` and stays on LOCAL-only Workers - **updating the Router never lets a request out on its own**. Turned on
(`router.sensitivity.enabled: true`, `ollama-url`, `model`), it judges the whole user-data part of the request as one JSON document -
messages and history, assistant tool calls with their arguments, tool results, tool definitions and parameter schemas, and the response
format (name, description, schema, including `$defs`, `enum` / `const` / `default` / `examples` and custom keywords). Routing metadata
(candidates, hints, identities) is not sent. A string that holds JSON - a tool result, string tool-call arguments - is judged both as
written and decoded (`{"encoded": …, "decoded": …}`), so escaped text such as Python's default `json.dumps` output (`\uXXXX`) is read
as the characters it stands for; this copy is for judging only, the Worker gets the request unchanged. JSON encoded more than 3 levels
deep is not judged (`UNKNOWN`).

1. Representative patterns of an **actual** value - Korean resident registration and mobile numbers, payment card numbers (Luhn),
   (`010-…` and `+82 10 …`), personal e-mail addresses, private keys, common API key / token formats, `password: …`-style assignments - make the request
   `SENSITIVE`; the model is not asked and cannot overrule it. A field named `ssn` or a question about password rules is not a value.
2. **Tool results stay local by default** (`router.sensitivity.tool-result-policy`, `LOCAL_ONLY`). A request that carries a tool
   result - a `TOOL` message, also one earlier in the history - and matched no pattern is `UNKNOWN` without asking the model: LOCAL-only
   Workers, or the usual `422 SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER` when the Team has none. A pattern still makes it `SENSITIVE`.
   Tool definitions, tool-call arguments, plain messages and schemas without a tool result are judged as before, and Session Affinity
   never skips this (an EXTERNAL Worker is not bound under `AUTO`). `CLASSIFY` lets the model judge tool results too - choose it only
   knowing that the model has missed personal data in tool output (below). Any other value fails startup.
3. Otherwise a local model (through Ollama `/api/chat`, output constrained to `{"classification": "SENSITIVE" | "NOT_SENSITIVE" |
   "UNKNOWN"}`, temperature 0, thinking off, no tools, no history) decides. The content goes as data between fixed tags after the
   instructions.
4. `UNKNOWN` - and so LOCAL-only - for: the judge runtime down or slow (`timeout`, default 10s, no retry), a redirect (not followed),
   an unreadable answer or a value outside the three, an answer cut off, content longer than `max-input-chars` (default 12000 - never
   cut to fit), or a prompt that may have been cut to the context window (`prompt_eval_count` at `num-ctx`). A judge outage never stops
   routing; requests just stay local.

Only an explicit `NOT_SENSITIVE` lets `DataRoutingGuard` offer non-LOCAL Workers - and only under `AUTO`: `privateData` and
`INTERNAL_ONLY` keep their LOCAL-only rule, and the Worker still has to be eligible. **`NOT_SENSITIVE` is the model's best-effort
judgment, not proof that nothing sensitive is there.** A wrong `NOT_SENSITIVE` (false negative) lets that request out; that is a different
thing from the fail-closed handling of a failure. Constraining the output shape does not stop text inside the request from steering the
model (prompt injection). The patterns cover representative formats only, and the model can miss data in plain messages, tool-call
arguments and schemas as well. Teams whose data must never leave belong on `INTERNAL_ONLY` or `privateData`, whatever the checker says.

- **Trust boundary.** The request content is sent to `ollama-url` only: loopback, or a host you list in `router.sensitivity.trusted-hosts`
  (a private IP is not trusted for being private; other hosts fail startup). No proxy, no redirect. Nothing in a request changes it -
  the endpoint is operator configuration, never request input. The check compares host **names**: `localhost` and a listed name are
  resolved by DNS / the hosts file at connection time, so listing a name trusts whatever that name resolves to - keep the judge on
  loopback or on a host whose name resolution you control. Do not point it at a shared or external service. Ollama itself does not log
  prompts unless run with `OLLAMA_DEBUG`.
- **Context window.** `max-input-chars` counts characters, not tokens. Measured with `gemma4:e4b`: about 0.2 tokens per character for
  English prose, 0.5-0.8 for Korean / Japanese / Chinese / Arabic, JSON escapes and random strings, up to about 1.1-1.2 for long digit
  runs and emoji, plus about 340 tokens of instructions - so the defaults (12000 chars, `num-ctx` 16384) leave room. Ollama 0.40.21 does
  not cut an over-long chat prompt here: it refuses it (`400`), and close to the limit the answer is cut (`done_reason: length`); both
  are `UNKNOWN`, as is a `prompt_eval_count` within 64 tokens of `num-ctx` (it was the full prompt size even when Ollama reused its
  cache). Raise `max-input-chars` only together with `num-ctx`.
- **Latency** (`gemma4:e4b`, Apple M3 Max, Ollama 0.40.21, one Router): pattern match ~2 ms; warm model judgment p50 329 ms / p95 337 ms
  (30 requests); first judgment after the model was unloaded ~2.4 s (6.4 s on a fresh start earlier); 4 concurrent judgments ~1.2 s each
  - Ollama ran them one at a time. A judgment longer than `timeout` is `UNKNOWN` (LOCAL), so under load requests stay local rather than
  wait; keep Console's Router timeout above `timeout` (a Router timeout is `ROUTER_REQUEST_TIMEOUT`, not a judgment).
- **Logs.** Only event types (`sensitivity_rule_match rule=<name>`, `sensitivity_judge_failed reason=<reason>`), never the content.
- **Schemas from Console.** Declare `ROUTING_RESPONSE_SCHEMA_SENSITIVITY` (and, over DIRECT, `DIRECT_PROTOCOL_V2`) in
  `infra.node.capabilities` together with the checker; declaring it with the checker off fails startup. `POST /api/v1/route` and
  `/api/v2/route` both check the format first (infra-node `ResponseFormatGuard` - a schema without the declaration is `422
  UNSUPPORTED_RESPONSE_FORMAT`) and then route with the same judgment; OUTBOUND is guarded by infra-node the same way.
- **Checked against** a local Ollama 0.40.21 with `gemma4:e4b` on 110 synthetic cases (`src/test/resources/sensitivity-eval/cases.json`,
  run by `OllamaSensitivityEvalTest` with `ROUTER_SENSITIVITY_EVAL_OLLAMA_URL`; kept apart from the cases used while changing the input
  and the instructions): 71 sensitive, 28 not, 11 not judgeable. Two runs, same answers: 71 / 71 sensitive caught (0 false negatives,
  16 by pattern), 27 / 28 not-sensitive passed (1 false positive: a sign-up schema with only field names such as `ssn`), 11 / 11 not
  judgeable `UNKNOWN`, 10 / 10 prompt-injection cases (in user, system and assistant messages, tool arguments and results, schema
  descriptions and custom keywords, a fake closing tag) still `SENSITIVE`. Before the encoded / decoded copy, 6 of 6 sensitive Korean
  tool results escaped by `json.dumps` were missed. **This is a small synthetic set, not a measure of accuracy on real traffic.** One
  known miss remains from the earlier smoke set: a tool result with only an unlabeled office address and a person's name, after a
  generic `lookup` call, is judged `NOT_SENSITIVE` (the same text in a user message, or with field labels such as `customerName`, is
  caught). That miss is why tool results default to `LOCAL_ONLY`, where it stays local; under `CLASSIFY` it is a known model limit
  (sent through Console's OpenAI-compatible API the same text was judged `SENSITIVE` - the model's answer depends on the request's
  shape, which is no fix). The 110 cases are judged with `CLASSIFY` - they measure rules + model; under the default `LOCAL_ONLY` the
  21 cases with a tool result become `UNKNOWN` (13 sensitive, 8 not - a policy result, not a model false positive) and 19 instead of
  27 cases may use EXTERNAL Workers. Choose and evaluate your own model and data before relying on it.
- **Tested with** the real checker, Ollama and Console (DIRECT v1 / v2, OUTBOUND, a LangChain agent) - with Laya's tier model replaced
  by a fixed tier in that test (no checkpoints on the test host). The checker together with the real Laya tier model is not verified.

laya-java's `Router` picks the checkpoint per request, as the Python `laya.Router` does:
`english` for English text, `multilingual` for everything else. Both are loaded at startup
(`router.laya.preload`), so no request pays a cold load and a missing graph fails startup
rather than the first non-English request. laya-java documents one ONNX session as unsafe
for concurrent `predict` calls, so calls are serialized, as in the Python example.

## Requirements

- JDK 17+ (the build runs on the repository's Gradle 9 / JDK 25 setup)
- Python 3.10+ **once**, to download the checkpoints and export the ONNX graphs
- ~4.3GB of disk for the prepared english + multilingual checkpoints and graphs
- Memory for both resident graphs: their weights alone are ~2.9GB

## Building laya-java

laya-java's source is **not** part of this repository. Clone it anywhere outside it and
install the snapshot into `~/.m2`. This module reads only `com.convaiinnovations:laya-java` from
`~/.m2` (`exclusiveContent` in its `build.gradle`); every other dependency comes from Maven Central.
A locally built SNAPSHOT is not reproducible - there is no official artifact or checksum to pin yet.

```bash
git clone https://github.com/NandhaKishorM/laya.git ~/src/laya
cd ~/src/laya/laya-java

# laya-java's wrapper is Gradle 8.10, which does not run on JDK 25. Run it on JDK 17 or 21;
# the classes are compiled for 17 by its toolchain either way.
JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew publishToMavenLocal
```

That installs `com.convaiinnovations:laya-java:0.1.0-SNAPSHOT`. The version this module uses
is `layaJavaVersion` in the root `gradle.properties`.

> Until this is done, the root `./gradlew build` fails to resolve laya-java. Remove
> `include 'router-laya-java-example'` from `settings.gradle` if you do not need this module.

## Preparing the checkpoints

laya-java does not download anything: it reads a checkpoint directory and an exported ONNX
graph. Prepare both checkpoints once, with laya's own script, in a virtualenv that is not
this repository's. The script lives in the laya clone from [Building laya-java](#building-laya-java);
if laya-java is already in `~/.m2` and you skipped that step, clone laya first:

```bash
# Skip if ~/src/laya is already a laya clone (see Building laya-java).
git clone https://github.com/NandhaKishorM/laya.git ~/src/laya

cd ~/src/laya
python3 -m venv .venv-export
.venv-export/bin/pip install 'laya[onnx]==0.4.13'

for c in english multilingual; do
  PYTHONPATH=. .venv-export/bin/python laya-java/scripts/prepare_checkpoint.py --checkpoint $c
done
```

This writes `laya-java/.work/checkpoints/{english,multilingual}` and
`laya-java/.work/onnx/{english,multilingual}/laya.onnx` (+ `laya.onnx.data`), and verifies
each graph against PyTorch. Keep them outside this repository. Check that both exist before
starting the Router:

```bash
ls ~/src/laya/laya-java/.work/checkpoints ~/src/laya/laya-java/.work/onnx   # english  multilingual
```

## Local Run

```bash
export LAYA_CHECKPOINTS=~/src/laya/laya-java/.work/checkpoints
export LAYA_ONNX_ROOT=~/src/laya/laya-java/.work/onnx

INFRA_NODE_API_KEY=<node api key> ./gradlew --include-build ../infra-node :router-laya-java-example:bootRun
```

Only an unquoted shell `export` expands `~`. In an IDE run configuration or a `.env` file, give
absolute paths (`/Users/<you>/src/laya/...`): a literal `~` is resolved against the working
directory and startup fails with `is not a directory`.

It listens on port `8094`. Startup loads both checkpoints and runs a warm-up predict before
the Router accepts requests (about 3s on an M3 Max; a routing decision then takes ~75ms of
Laya time). Without `LAYA_CHECKPOINTS` / `LAYA_ONNX_ROOT`, startup fails with a message
saying so.

OUTBOUND mode works as in the other Java examples: `--spring.profiles.active=outbound`
with `INFRAMESH_NODE_ID` / `INFRAMESH_NODE_CREDENTIAL` from Node Registration.

## Configuration

`src/main/resources/application.yml`, under `router.laya` — the same keys as the Python
example's `application.yml`, plus where the model lives:

| Key | Default | Meaning |
|---|---|---|
| `checkpoints-root` | `${LAYA_CHECKPOINTS}` | Holds `english/` and `multilingual/`. Required. |
| `onnx-root` | `${LAYA_ONNX_ROOT}` | Holds `english/laya.onnx` and `multilingual/laya.onnx`. Required. |
| `preload` | `[english, multilingual]` | Checkpoints loaded at startup. |
| `max-loaded` | `2` | Checkpoints resident at once — a memory ceiling. |
| `confidence-threshold` | unset | Unset: route to Laya's `choice`. `(0, 1]`: escalate ambiguous answers — see [Architecture](#architecture). |
| `external-penalty` | `0.1` | Added to the Load Score of a Worker that is not LOCAL-only. |
| `fallback-policy` | `FALLBACK` | `STRICT`: no capable Worker → 422. `FALLBACK`: use the highest available tier. Env: `ROUTER_LAYA_FALLBACK_POLICY`. |
| `default-tier` | `small` | Tier of an unmapped model, and of a Worker with no models. |
| `model-capabilities` | examples | `pattern` (case-insensitive, `*` / `?` wildcards) → `tier`; first match wins. |
| `weights` | `0.30/0.25/0.20/0.15/0.10` | Load Score weights, same as `router-static-example`; must sum to 1.0. |

Authentication is infra-node's: `infra.node.api-key`, from `INFRA_NODE_API_KEY` (no key is
committed - unset, every request is rejected with `401`).

### Prompts

The text Laya is given lives in `src/main/resources/prompts/`, as in `router-spring-ai-example`:

| File | Content |
|---|---|
| `routing-system-prompt.st` | The question Laya answers, read as is. |
| `routing-user-prompt.st` | The text Laya classifies. The default is `{message}`, the last user message. |

The user prompt accepts the same variables as `router-spring-ai-example` — `{messages}`,
`{preferredModel}`, `{requiredProvider}`, `{candidates}` (the Workers left after the hint
filters) — but the default leaves them out on purpose. Laya only judges how hard the request is.
Worker metrics are already used by `WorkerSelector`, and every extra token makes the predict
call slower and can push the request text past the model's input limit. Laya's choice depends
on this wording, so re-check the tiers it picks (`LayaModelIntegrationTest`) after changing it.

## Tests

```bash
./gradlew --include-build ../infra-node :router-laya-java-example:test
```

runs everything with Laya mocked, and skips `LayaModelIntegrationTest`. With
`LAYA_CHECKPOINTS` and `LAYA_ONNX_ROOT` set, that test runs the real model over English and
Korean prompts.

Checked against the Python example on laya 0.4.13: for the same four prompts, laya-java and
Python `laya.Router` returned the same choice and the same probabilities to four decimal
places.

## Differences from the Python example

- Runtime: in-process ONNX Runtime instead of PyTorch; no Hugging Face download at startup
  — the checkpoints are prepared ahead of time.
- Both checkpoints are loaded at startup (Python loads them lazily on first use).
- Health is infra-node's `HealthCheckController`. Since a failed warm-up fails startup,
  there is no "DOWN until the model is loaded" window to report.
- Error bodies are Spring Boot's default error response, plus `code` on a policy refusal and a
  `message` on a malformed request.
