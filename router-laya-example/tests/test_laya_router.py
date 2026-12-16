"""Laya adapter and HTTP contract tests.

Laya itself is always replaced by a fake engine: what the model judges for a given
prompt is not deterministic and is deliberately not asserted here.
"""

import time
import uuid

import pytest
from fastapi.testclient import TestClient

from app.config import FallbackPolicy, ModelCapabilityRule, Settings
from app.laya_router import QUESTIONS, WARM_UP_PROMPT, LayaRouter, TierDecision
from app.main import create_app
from app.models import ChatMessage, RoutingError, RoutingRequest, WorkerTier
from app.prompt_builder import PromptBuilder

API_KEY = str(uuid.uuid4())  # test-only key, new on every run


class FakeEngine:
    def __init__(self, choice="medium", error=None):
        self.choice = choice
        self.error = error
        self.prompts = []

    def predict(self, prompt, questions):
        assert questions is QUESTIONS
        self.prompts.append(prompt)
        if self.error and prompt != WARM_UP_PROMPT:
            raise self.error
        return {"answers": {"worker": {"type": "choice", "choice": self.choice,
                                       "probabilities": {"small": 0.1, "medium": 0.6, "powerful": 0.3}}}}


def warmed_up(engine) -> LayaRouter:
    laya = LayaRouter(engine_factory=lambda: engine)
    laya.warm_up()
    return laya


# --- LayaRouter ---------------------------------------------------------------------------


def test_creates_the_engine_once_and_becomes_ready_only_after_warm_up():
    created = []
    engine = FakeEngine()
    laya = LayaRouter(engine_factory=lambda: created.append(engine) or engine)

    assert not laya.created and not laya.ready

    laya.warm_up()
    laya.classify("first")
    laya.classify("second")

    assert laya.created and laya.ready
    assert len(created) == 1
    assert engine.prompts == [WARM_UP_PROMPT, "first", "second"]


def test_is_not_ready_when_warm_up_fails():
    class BrokenEngine:
        def predict(self, prompt, questions):
            raise RuntimeError("checkpoint download failed")

    laya = LayaRouter(engine_factory=BrokenEngine)

    with pytest.raises(RuntimeError):
        laya.warm_up()
    assert not laya.ready


@pytest.mark.parametrize("choice, tier", [
    ("small", WorkerTier.SMALL),
    ("medium", WorkerTier.MEDIUM),
    ("POWERFUL", WorkerTier.POWERFUL),
])
def test_converts_the_laya_choice_to_a_worker_tier(choice, tier):
    decision = warmed_up(FakeEngine(choice)).classify("anything")

    assert decision.tier is tier
    assert decision.probabilities == {"small": 0.1, "medium": 0.6, "powerful": 0.3}


def test_reads_an_object_shaped_result_too():
    class Answer:
        choice = "powerful"
        probabilities = None

    class Result:
        answers = {"worker": Answer()}

    class ObjectEngine:
        def predict(self, prompt, questions):
            return Result()

    assert warmed_up(ObjectEngine()).classify("anything").tier is WorkerTier.POWERFUL


@pytest.mark.parametrize("engine", [FakeEngine(choice="gigantic"), FakeEngine(choice=None),
                                    FakeEngine(error=RuntimeError("boom"))])
def test_reports_an_unusable_laya_answer_as_bad_gateway(engine):
    with pytest.raises(RoutingError) as error:
        warmed_up(engine).classify("anything")

    assert error.value.status == 502


def test_refuses_to_classify_before_warm_up():
    with pytest.raises(RoutingError) as error:
        LayaRouter(engine_factory=FakeEngine).classify("anything")

    assert error.value.status == 502


# --- PromptBuilder ------------------------------------------------------------------------


def _decision(tier, small, medium, powerful):
    return TierDecision(tier=tier, probabilities={"small": small, "medium": medium, "powerful": powerful})


@pytest.mark.parametrize(
    "decision, threshold, expected",
    [
        # No threshold: Laya's choice.
        (_decision(WorkerTier.MEDIUM, 0.30, 0.36, 0.34), None, WorkerTier.MEDIUM),
        # A confident choice is kept.
        (_decision(WorkerTier.MEDIUM, 0.05, 0.90, 0.05), 0.8, WorkerTier.MEDIUM),
        # An ambiguous choice escalates.
        (_decision(WorkerTier.MEDIUM, 0.30, 0.36, 0.34), 0.8, WorkerTier.POWERFUL),
        # Never below Laya's choice.
        (_decision(WorkerTier.POWERFUL, 0.00, 0.40, 0.60), 0.3, WorkerTier.POWERFUL),
        # No probabilities: Laya's choice.
        (TierDecision(tier=WorkerTier.SMALL), 0.8, WorkerTier.SMALL),
        # Rounding keeps the total under the threshold: the most capable tier.
        (_decision(WorkerTier.SMALL, 0.5, 0.2, 0.2999), 1.0, WorkerTier.POWERFUL),
    ],
)
def test_required_tier_escalates_an_ambiguous_answer(decision, threshold, expected):
    assert decision.required_tier(threshold) == expected


@pytest.mark.parametrize("threshold", [0.0, -0.1, 1.5])
def test_confidence_threshold_must_be_in_the_unit_interval(threshold):
    with pytest.raises(ValueError):
        Settings(security_enabled=False, confidence_threshold=threshold)


def test_prompt_is_the_last_user_message():
    request = RoutingRequest(messages=[
        ChatMessage(role="SYSTEM", content="You are helpful."),
        ChatMessage(role="USER", content="first question"),
        ChatMessage(role="ASSISTANT", content="an answer"),
        ChatMessage(role="USER", content="  second question  "),
        ChatMessage(role="ASSISTANT", content=None),
    ])

    assert PromptBuilder().build(request) == "second question"


def test_prompt_is_none_when_there_is_no_message_content():
    assert PromptBuilder().build(RoutingRequest(messages=[])) is None
    assert PromptBuilder().build(RoutingRequest(messages=[ChatMessage(role="USER", content=" ")])) is None


# --- HTTP contract ------------------------------------------------------------------------


def worker(worker_id, model, location="LOCAL", request_count=0):
    return {"workerId": worker_id, "name": f"worker-{worker_id}", "provider": "OLLAMA",
            "models": [{"provider": "OLLAMA", "modelName": model, "executionLocation": location}],
            "currentRequestCount": request_count, "queueSize": 0, "averageLatency": 120.5,
            "someFutureField": "ignored"}


def routing_request(workers, routing=None):
    return {"sessionId": "session-1", "messages": [{"role": "USER", "content": "hello"}],
            "options": None, "routing": routing, "tools": [], "toolChoice": None, "workers": workers}


@pytest.fixture
def engine():
    return FakeEngine("medium")


@pytest.fixture
def client(engine):
    settings = Settings(api_key=API_KEY, fallback_policy=FallbackPolicy.STRICT, model_capabilities=(
        ModelCapabilityRule("gemma3:4b", WorkerTier.SMALL),
        ModelCapabilityRule("qwen3:8b", WorkerTier.MEDIUM),
    ))
    app = create_app(settings=settings, laya_router=LayaRouter(engine_factory=lambda: engine))
    with TestClient(app, headers={"X-Infra-Api-Key": API_KEY}) as test_client:
        yield test_client


def test_route_returns_only_the_selected_worker_id(client, engine):
    response = client.post("/api/v1/route", json=routing_request([worker(1, "gemma3:4b"), worker(2, "qwen3:8b")]))

    assert response.status_code == 200
    assert response.json() == {"workerId": 2}
    # Warm-up ran at startup, then Laya saw the message text - not the request JSON.
    assert engine.prompts == [WARM_UP_PROMPT, "hello"]


def test_route_rejects_no_worker_candidates_without_calling_laya(client, engine):
    response = client.post("/api/v1/route", json=routing_request([]))

    assert response.status_code == 422
    assert response.json()["status"] == 422
    assert response.json()["path"] == "/api/v1/route"
    assert engine.prompts == [WARM_UP_PROMPT]


def test_route_rejects_when_a_hard_routing_hint_leaves_no_worker(client, engine):
    response = client.post("/api/v1/route",
                           json=routing_request([worker(1, "qwen3:8b")], {"requiredProvider": "VLLM"}))

    assert response.status_code == 422
    assert engine.prompts == [WARM_UP_PROMPT]


def test_route_reports_a_laya_failure_as_bad_gateway(client, engine):
    engine.error = RuntimeError("boom")

    response = client.post("/api/v1/route", json=routing_request([worker(1, "qwen3:8b")]))

    assert response.status_code == 502


@pytest.mark.parametrize("headers", [{"X-Infra-Api-Key": ""}, {"X-Infra-Api-Key": "wrong"}])
def test_api_requires_the_node_api_key(client, headers):
    assert client.get("/api/v1/health", headers=headers).status_code == 401
    assert client.post("/api/v1/route", headers=headers, json=routing_request([])).status_code == 401


@pytest.mark.parametrize("api_key", [None, "", "  "])
def test_security_enabled_without_an_api_key_refuses_to_start(api_key):
    with pytest.raises(ValueError, match="security.enabled"):
        Settings(api_key=api_key)


def test_missing_api_key_in_the_environment_fails_startup_unless_security_is_explicitly_disabled(monkeypatch):
    monkeypatch.delenv("INFRA_NODE_API_KEY", raising=False)

    monkeypatch.delenv("SECURITY_ENABLED")
    with pytest.raises(ValueError, match="security.enabled"):
        Settings.load()

    monkeypatch.setenv("SECURITY_ENABLED", "false")
    assert Settings.load().security_enabled is False

    monkeypatch.setenv("SECURITY_ENABLED", "flase")
    with pytest.raises(ValueError):
        Settings.load()


def test_api_key_in_the_environment_enables_authentication_by_default(monkeypatch):
    monkeypatch.delenv("SECURITY_ENABLED")
    monkeypatch.setenv("INFRA_NODE_API_KEY", API_KEY)

    settings = Settings.load()

    assert settings.security_enabled is True and settings.api_key == API_KEY


def test_api_key_is_a_uuid_compared_in_canonical_form_like_infra_node():
    assert Settings(api_key=API_KEY.upper()).api_key == API_KEY
    with pytest.raises(ValueError, match="UUID"):
        Settings(api_key="not-a-uuid")


def test_null_collections_are_read_as_empty_lists_like_the_java_records():
    request = RoutingRequest.model_validate({
        "messages": [{"role": "ASSISTANT", "content": None, "toolCalls": None}],
        "options": {"temperature": 0.2, "maxTokens": 256, "topP": None},
        "routing": {"requiredCapabilities": None, "privateData": None},
        "tools": None,
        "toolChoice": {"mode": "TOOL", "toolName": "search"},
        "workers": [{"workerId": 7, "models": None}],
    })

    assert request.tools == [] and request.routing.required_capabilities == []
    assert request.messages[0].tool_calls == [] and request.workers[0].models == []
    assert request.options.max_tokens == 256 and request.tool_choice.tool_name == "search"
    assert RoutingRequest.model_validate({}).workers == []


def test_explicitly_disabled_security_accepts_requests_without_a_key():
    app = create_app(settings=Settings(security_enabled=False), laya_router=LayaRouter(engine_factory=FakeEngine))
    with TestClient(app) as unauthenticated:
        assert unauthenticated.get("/api/v1/health").status_code == 200


def test_health_follows_the_node_health_contract(client):
    response = client.get("/api/v1/health")

    assert response.status_code == 200
    body = response.json()
    assert set(body) == {"status", "system", "runtime"}
    assert body["status"] == "UP"
    assert set(body["system"]) == {"cpu", "memory", "gpus"}
    assert set(body["system"]["memory"]) == {"total", "used", "available"}
    assert body["runtime"] == {"activeRequests": 0}


# --- Request deadline (timeoutMillis, minimal: expired requests only) ------------------------


def _with_budget(budget, **extra):
    body = routing_request([worker(1, "gemma3:4b"), worker(2, "qwen3:8b")])
    body.update(extra)
    if budget != "absent":
        body["timeoutMillis"] = budget
    return body


@pytest.mark.parametrize("budget", ["absent", None, 1_000, 5_000, 2**63 - 1])
def test_absent_null_or_positive_budget_routes_as_before(client, engine, budget):
    response = client.post("/api/v1/route", json=_with_budget(budget))

    assert response.status_code == 200
    assert response.json() == {"workerId": 2}


@pytest.mark.parametrize("budget", [0, -1, -(2**63)])
def test_expired_budget_is_refused_without_routing(client, engine, budget):
    before = len(engine.prompts)

    response = client.post("/api/v1/route", json=_with_budget(budget))

    assert response.status_code == 504
    body = response.json()
    assert body["message"] == "Request deadline (timeoutMillis) exceeded." and "code" not in body
    assert body["path"] == "/api/v1/route"
    assert len(engine.prompts) == before, "Laya must not run for an expired request"
    # The next request routes normally.
    assert client.post("/api/v1/route", json=_with_budget(5_000)).json() == {"workerId": 2}


# --- Request deadline while waiting for the predict lock (RC-5 D1) ---------------------------


def test_budget_running_out_while_waiting_for_the_lock_answers_504_without_predict():
    engine = FakeEngine()
    laya = warmed_up(engine)
    before = len(engine.prompts)
    laya._predict_lock.acquire()                     # another request is predicting
    try:
        with pytest.raises(RoutingError) as refused:
            laya.classify("waits", deadline=time.monotonic() + 0.05)
    finally:
        laya._predict_lock.release()

    assert refused.value.status == 504 and refused.value.message == "Request deadline (timeoutMillis) exceeded."
    assert len(engine.prompts) == before, "predict must not run for a request whose budget ran out"
    assert not laya._predict_lock.locked()
    assert laya.classify("next").tier == WorkerTier.MEDIUM


def test_budget_running_out_right_after_getting_the_lock_skips_predict_and_releases_it(monkeypatch):
    engine = FakeEngine()
    laya = warmed_up(engine)
    before = len(engine.prompts)
    clock = iter([0.0, 2.0])                        # before the wait: 1 s left; right after the lock: past the deadline
    monkeypatch.setattr("app.laya_router.time.monotonic", lambda: next(clock))

    with pytest.raises(RoutingError) as refused:
        laya.classify("late", deadline=1.0)

    assert refused.value.status == 504
    assert len(engine.prompts) == before
    assert not laya._predict_lock.locked()


def test_expired_deadline_does_not_wait_for_the_lock():
    engine = FakeEngine()
    laya = warmed_up(engine)
    laya._predict_lock.acquire()
    try:
        started = time.monotonic()
        with pytest.raises(RoutingError):
            laya.classify("expired", deadline=started - 1)
        assert time.monotonic() - started < 0.05
    finally:
        laya._predict_lock.release()


def test_a_running_predict_is_not_interrupted_when_the_budget_runs_out():
    class SlowEngine(FakeEngine):
        def predict(self, prompt, questions):
            if prompt != WARM_UP_PROMPT:
                time.sleep(0.2)
            return super().predict(prompt, questions)

    laya = warmed_up(SlowEngine())
    # The budget runs out during predict: the result is still returned (the limit of D1 - only the lock wait is bounded).
    assert laya.classify("slow", deadline=time.monotonic() + 0.05).tier == WorkerTier.MEDIUM
    assert not laya._predict_lock.locked()


def test_route_answers_504_when_the_budget_runs_out_waiting_for_another_predict(engine):
    laya = LayaRouter(engine_factory=lambda: engine)
    settings = Settings(api_key=API_KEY, fallback_policy=FallbackPolicy.STRICT, model_capabilities=(
        ModelCapabilityRule("gemma3:4b", WorkerTier.SMALL),
        ModelCapabilityRule("qwen3:8b", WorkerTier.MEDIUM),
    ))
    with TestClient(create_app(settings=settings, laya_router=laya), headers={"X-Infra-Api-Key": API_KEY}) as test_client:
        before = len(engine.prompts)
        laya._predict_lock.acquire()
        try:
            response = test_client.post("/api/v1/route", json=_with_budget(100))
        finally:
            laya._predict_lock.release()

        assert response.status_code == 504
        body = response.json()
        assert body["message"] == "Request deadline (timeoutMillis) exceeded." and "code" not in body
        assert len(engine.prompts) == before
        assert test_client.post("/api/v1/route", json=_with_budget(5_000)).json() == {"workerId": 2}


def test_expired_budget_does_not_bypass_authentication(client, engine):
    headers = {"X-Infra-Api-Key": "wrong"}
    assert client.post("/api/v1/route", headers=headers, json=_with_budget(0)).status_code == 401


def test_policy_violation_with_a_valid_budget_keeps_its_refusal(client, engine):
    external = {"workerId": 3, "provider": "OPENAI", "models": [{"provider": "OPENAI", "modelName": "gpt-4o", "executionLocation": "EXTERNAL"}]}
    body = routing_request([external])
    body.update({"timeoutMillis": 5_000, "dataRoutingPolicy": "INTERNAL_ONLY"})

    response = client.post("/api/v1/route", json=body)

    assert response.status_code == 422
    assert response.json()["code"] == "INTERNAL_ONLY_NO_LOCAL_WORKER"


@pytest.mark.parametrize("budget", ["soon", {"ms": 1}, 1.5])
def test_malformed_budget_is_a_bad_request(client, engine, budget):
    assert client.post("/api/v1/route", json=_with_budget(budget)).status_code == 400


@pytest.mark.parametrize("path", ["/docs", "/redoc", "/openapi.json", "/docs/oauth2-redirect"])
def test_interactive_docs_and_schema_are_not_served(client, path):
    # AU-08: these sat outside the /api/v1 API key check.
    assert client.get(path, headers={"X-Infra-Api-Key": ""}).status_code == 404
