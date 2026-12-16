"""InfraMesh Router (Laya) - FastAPI application.

Exposes the same external contract as the Java Router examples:

    POST /api/v1/route   RoutingRequest -> RoutingResponse
    GET  /api/v1/health  NodeHealthResponse

``/route`` is a routing decision only: it never runs inference and never calls a Worker.
There is intentionally no ``/stream`` endpoint.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import platform
import secrets
import shutil
import subprocess
import time
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from http import HTTPStatus
from typing import Optional

import psutil
from fastapi import FastAPI, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from app.config import Settings
from app.data_routing import DataRoutingGuard, SensitivityChecker, not_configured, policy_of
from app.laya_router import DEADLINE_EXCEEDED_MESSAGE, LayaRouter
from app.models import (
    CpuInfo,
    DataRoutingPolicy,
    GpuInfo,
    MemoryInfo,
    NodeHealthResponse,
    RoutingError,
    RoutingRequest,
    RoutingResponse,
    RuntimeInfo,
    SystemInfo,
)
from app.prompt_builder import PromptBuilder
from app.worker_selector import UNPROCESSABLE_ENTITY, WorkerSelector

log = logging.getLogger("router.laya")

API_KEY_HEADER = "X-Infra-Api-Key"
API_PATH_PREFIX = "/api/v1"
MIB_TO_BYTES = 1024 * 1024


def create_app(
    settings: Optional[Settings] = None,
    laya_router: Optional[LayaRouter] = None,
    sensitivity_checker: Optional[SensitivityChecker] = None,
) -> FastAPI:
    logging.basicConfig(level=os.environ.get("LOG_LEVEL", "INFO").upper(), format="%(asctime)s %(levelname)s %(name)s %(message)s")

    settings = settings or Settings.load()
    # The one Laya adapter for the lifetime of the process - never created per request.
    laya = laya_router or LayaRouter()
    prompt_builder = PromptBuilder()
    worker_selector = WorkerSelector(settings)
    data_routing_guard = DataRoutingGuard(sensitivity_checker or not_configured)

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        if not settings.security_enabled:
            log.warning("security.enabled is false: %s requests are NOT authenticated.", API_PATH_PREFIX)
        if sensitivity_checker is None:
            log.warning("No sensitivity checker is configured: requests with DataRoutingPolicy AUTO (or none) "
                        "are routed to LOCAL-only workers only.")

        # Load (and on first run download) the Laya checkpoint before serving, so the
        # first real routing request does not pay the model-loading cost. The server
        # does not accept requests until this completes; if it fails, startup fails.
        started = time.perf_counter()
        await asyncio.to_thread(laya.warm_up)
        log.info("Laya warm-up completed in %.0f ms; Router is READY.", _elapsed_ms(started))
        yield

    # AU-08: no interactive docs / schema endpoints (/docs, /redoc, /openapi.json). They sat outside the API key check (only
    # /api/v1 is authenticated) and the Java Router examples expose none - the contract is documented in the README instead.
    app = FastAPI(title="InfraMesh Router (Laya)", lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    # --- Authentication (same rule as infra-node's NodeApiKeyServletFilter) -------------

    @app.middleware("http")
    async def node_api_key_filter(request: Request, call_next):
        if settings.security_enabled and request.url.path.startswith(API_PATH_PREFIX):
            request_api_key = request.headers.get(API_KEY_HEADER)
            if request_api_key is None or not secrets.compare_digest(
                request_api_key.encode(), settings.api_key.encode()
            ):
                return Response(status_code=HTTPStatus.UNAUTHORIZED)
        return await call_next(request)

    # --- Error responses ----------------------------------------------------------------

    @app.exception_handler(RoutingError)
    async def routing_error_handler(request: Request, error: RoutingError):
        log.warning("Routing failed (%s): %s", error.status, error.message)
        return _error_response(request, error.status, error.message, error.code)

    @app.exception_handler(RequestValidationError)
    async def validation_error_handler(request: Request, error: RequestValidationError):
        # The validator's own message is not echoed: it may quote the request content.
        if any("dataRoutingPolicy" in err.get("loc", ()) for err in error.errors()):
            allowed = ", ".join(policy.value for policy in DataRoutingPolicy)
            return _error_response(request, HTTPStatus.BAD_REQUEST,
                                   f"Malformed RoutingRequest: dataRoutingPolicy must be one of [{allowed}].")
        return _error_response(request, HTTPStatus.BAD_REQUEST, "Malformed RoutingRequest.")

    # --- API ----------------------------------------------------------------------------

    @app.get(API_PATH_PREFIX + "/health", response_model=NodeHealthResponse)
    def health() -> NodeHealthResponse:
        return NodeHealthResponse(
            status="UP" if laya.ready else "DOWN",
            system=SystemInfo(cpu=_cpu_info(), memory=_memory_info(), gpus=_gpu_info()),
            # As in infra-node, a Router's routing decisions are not "active requests"
            # (that counter is for Worker inference).
            runtime=RuntimeInfo(active_requests=0),
        )

    # A plain ``def``: FastAPI runs it in its threadpool, so the blocking Laya predict
    # never stalls the event loop.
    @app.post(API_PATH_PREFIX + "/route", response_model=RoutingResponse)
    def route(request: RoutingRequest) -> RoutingResponse:
        # Already expired (timeoutMillis 0 or negative): refuse before any routing work, as the Java Router examples do (504, no
        # Worker, no fallback). Authentication (middleware) and request validation have already run.
        if request.timeout_millis is not None and request.timeout_millis <= 0:
            raise RoutingError(HTTPStatus.GATEWAY_TIMEOUT, DEADLINE_EXCEEDED_MESSAGE)
        # Positive budget: measured from here on the monotonic clock. Only the wait for the predict
        # lock honours it (LayaRouter.classify) - a running predict cannot be stopped.
        deadline = time.monotonic() + request.timeout_millis / 1000 if request.timeout_millis is not None else None
        total_started = time.perf_counter()

        selection_started = time.perf_counter()
        local_only = data_routing_guard.local_only_requirement(request)
        eligible = worker_selector.filter_by_hints(request.workers, request.routing, local_only)
        selection_ms = _elapsed_ms(selection_started)

        prompt = prompt_builder.build(request)
        if prompt is None:
            raise RoutingError(UNPROCESSABLE_ENTITY, "The routing request contains no message content to route on.")

        laya_started = time.perf_counter()
        decision = laya.classify(prompt, deadline)
        laya_ms = _elapsed_ms(laya_started)

        required_tier = decision.required_tier(settings.confidence_threshold)

        selection_started = time.perf_counter()
        selected = worker_selector.select(required_tier, eligible)
        worker_selector.verify_selection(selected, local_only)
        selection_ms += _elapsed_ms(selection_started)

        # The user's prompt is never logged.
        fields = {
            "event": "routing_decision",
            "sessionId": request.session_id,
            "dataRoutingPolicy": policy_of(request).value,
            "localOnly": local_only.code if local_only else "none",
            "layaTier": decision.tier.value,
            "requiredTier": required_tier.value,
            "candidateWorkerCount": len(request.workers or []),
            "selectedWorkerId": selected.worker_id,
            "layaLatencyMs": round(laya_ms, 2),
            "workerSelectionLatencyMs": round(selection_ms, 2),
            "totalRoutingLatencyMs": round(_elapsed_ms(total_started), 2),
        }
        log.info(json.dumps(fields))
        if log.isEnabledFor(logging.DEBUG):
            log.debug(json.dumps({"event": "laya_probabilities", "sessionId": request.session_id,
                                  "probabilities": decision.probabilities}))

        return RoutingResponse(worker_id=selected.worker_id)

    return app


def _elapsed_ms(started: float) -> float:
    return (time.perf_counter() - started) * 1000.0


def _error_response(request: Request, status: int, message: str, code: Optional[str] = None) -> JSONResponse:
    # Same shape as the Spring Boot error body the Java Router examples return, with "code" for
    # a refusal Console must tell apart (e.g. PRIVATE_DATA_NO_LOCAL_WORKER).
    content = {
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "status": int(status),
        "error": HTTPStatus(status).phrase,
    }
    if code is not None:
        content["code"] = code
    content["message"] = message
    content["path"] = request.url.path
    return JSONResponse(status_code=int(status), content=content)


# --- Node health collection (NodeHealthResponse.system) ---------------------------------


def _cpu_info() -> CpuInfo:
    return CpuInfo(name=platform.processor() or platform.machine(), usage=round(psutil.cpu_percent(interval=None), 2))


def _memory_info() -> MemoryInfo:
    memory = psutil.virtual_memory()
    return MemoryInfo(total=memory.total, used=memory.total - memory.available, available=memory.available)


def _gpu_info() -> list[GpuInfo]:
    # CPU-only nodes are supported: no nvidia-smi simply means no GPUs are reported.
    if shutil.which("nvidia-smi") is None:
        return []
    try:
        output = subprocess.run(
            ["nvidia-smi", "--query-gpu=index,name,utilization.gpu,memory.total,memory.used,memory.free",
             "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=3, check=True,
        ).stdout
    except (OSError, subprocess.SubprocessError):
        return []

    gpus = []
    for line in output.splitlines():
        values = [value.strip() for value in line.split(",")]
        if len(values) != 6:
            continue
        try:
            gpus.append(GpuInfo(
                index=int(values[0]), name=values[1], usage=float(values[2]),
                total_memory=int(values[3]) * MIB_TO_BYTES,
                used_memory=int(values[4]) * MIB_TO_BYTES,
                available_memory=int(values[5]) * MIB_TO_BYTES,
            ))
        except ValueError:
            continue
    return gpus


app = create_app()
