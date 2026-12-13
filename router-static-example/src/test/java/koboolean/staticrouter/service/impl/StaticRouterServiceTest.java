package koboolean.staticrouter.service.impl;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.router.ModelInfo;
import com.inframesh.node.dto.router.RoutingHints;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.router.RoutingResponse;
import com.inframesh.node.dto.router.WorkerCandidate;
import com.inframesh.node.enums.DataRoutingPolicy;
import com.inframesh.node.enums.ExecutionLocation;
import koboolean.staticrouter.config.StaticRouterProperties;
import koboolean.staticrouter.config.StaticRouterWeights;
import koboolean.staticrouter.error.RoutingRejectedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StaticRouterServiceTest {

    private StaticRouterServiceImpl service;

    @BeforeEach
    void setUp() {
        StaticRouterWeights weights = new StaticRouterWeights();
        weights.setRequestCount(0.30);
        weights.setQueueSize(0.25);
        weights.setLatency(0.20);
        weights.setGpuUsage(0.15);
        weights.setVramUsage(0.10);
        service = new StaticRouterServiceImpl(weights, new StaticRouterProperties());
    }

    @Test
    void picksTheLeastLoadedWorkerAmongHighMediumAndLowLoad() {
        WorkerCandidate high = candidate(1L, 8, 5, 2400, 90, 85);
        WorkerCandidate low = candidate(2L, 3, 1, 900, 50, 60);
        WorkerCandidate medium = candidate(3L, 5, 0, 1200, 65, 70);

        RoutingResponse response = service.route(routingRequest(null, List.of(high, low, medium)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void prefersTheWorkerWithTheEmptierQueueWhenOtherwiseSimilar() {
        WorkerCandidate busyQueue = candidate(1L, 2, 10, 500, 40, 40);
        WorkerCandidate emptyQueue = candidate(2L, 2, 0, 500, 40, 40);

        RoutingResponse response = service.route(routingRequest(null, List.of(busyQueue, emptyQueue)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void prefersTheWorkerWithLowerGpuAndVramUsageWhenOtherwiseSimilar() {
        WorkerCandidate overloaded = candidate(1L, 2, 1, 500, 98, 95);
        WorkerCandidate healthy = candidate(2L, 2, 1, 500, 40, 50);

        RoutingResponse response = service.route(routingRequest(null, List.of(overloaded, healthy)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void prefersTheWorkerWithLowerLatencyWhenOtherwiseSimilar() {
        WorkerCandidate slow = candidate(1L, 2, 1, 5000, 40, 40);
        WorkerCandidate fast = candidate(2L, 2, 1, 500, 40, 40);

        RoutingResponse response = service.route(routingRequest(null, List.of(slow, fast)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void doesNotFavorACpuWorkerJustBecauseItHasNoGpuMetrics() {
        // A CPU-only worker (gpuUsage/vramUsage == null) must not automatically beat a
        // GPU worker that reports low, healthy usage - only real load comparisons should.
        WorkerCandidate cpuOnly = candidateWithoutGpu(1L, 5, 5, 2000);
        WorkerCandidate healthyGpu = candidate(2L, 1, 0, 200, 20, 20);

        RoutingResponse response = service.route(routingRequest(null, List.of(cpuOnly, healthyGpu)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void doesNotAssumeAWorkerThatReportsNoMetricsIsIdle() {
        WorkerCandidate unknown = new WorkerCandidate(1L, "worker-1", null, List.of(local("OLLAMA", "qwen3")), "OLLAMA",
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        WorkerCandidate busy = candidate(2L, 6, 3, 1500, 80, 80);

        RoutingResponse response = service.route(routingRequest(null, List.of(unknown, busy)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void scoresACpuOnlyWorkerOnItsCpuAndMemoryUsage() {
        WorkerCandidate saturatedCpu = cpuOnly(1L, 2, 95, 90);
        WorkerCandidate idleCpu = cpuOnly(2L, 2, 10, 30);

        RoutingResponse response = service.route(routingRequest(null, List.of(saturatedCpu, idleCpu)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void usesSystemMemoryForAGpuWithUnifiedMemory() {
        // Apple Silicon reports GPU usage but no VRAM: its memory is the system memory.
        WorkerCandidate memoryBound = unifiedMemory(1L, 40, 95);
        WorkerCandidate memoryFree = unifiedMemory(2L, 40, 20);

        RoutingResponse response = service.route(routingRequest(null, List.of(memoryBound, memoryFree)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void prefersALocalWorkerOverASlightlyLessLoadedExternalOne() {
        // Load scores 0.30 vs 0.225: the external Worker is less loaded, but not by the 0.1 penalty.
        WorkerCandidate local = withLoad(candidateWithModel(1L, local("OLLAMA", "qwen3")), 4);
        WorkerCandidate external = withLoad(candidateWithModel(2L, external("OPENAI", "gpt-4o")), 3);

        RoutingResponse response = service.route(externalAllowed(List.of(local, external)));

        assertThat(response.workerId()).isEqualTo(1L);
    }

    @Test
    void stillUsesAnExternalWorkerThatIsClearlyLessLoaded() {
        WorkerCandidate local = withLoad(candidateWithModel(1L, local("OLLAMA", "qwen3")), 10);
        WorkerCandidate external = withLoad(candidateWithModel(2L, external("OPENAI", "gpt-4o")), 0);

        RoutingResponse response = service.route(externalAllowed(List.of(local, external)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    @Test
    void treatsAnUnknownExecutionLocationLikeAnExternalOne() {
        WorkerCandidate local = withLoad(candidateWithModel(1L, local("OLLAMA", "qwen3")), 4);
        WorkerCandidate unknown = withLoad(candidateWithModel(2L, new ModelInfo("OLLAMA", "qwen3", null)), 3);

        RoutingResponse response = service.route(externalAllowed(List.of(local, unknown)));

        assertThat(response.workerId()).isEqualTo(1L);
    }

    @Test
    void handlesNullGpuAndVramMetricsWithoutError() {
        WorkerCandidate cpuOnly = candidateWithoutGpu(1L, 2, 1, 500);

        RoutingResponse response = service.route(routingRequest(null, List.of(cpuOnly)));

        assertThat(response.workerId()).isEqualTo(1L);
    }

    @Test
    void handlesAllZeroMetricsWithoutDivisionByZeroErrors() {
        WorkerCandidate a = candidate(1L, 0, 0, 0, 0, 0);
        WorkerCandidate b = candidate(2L, 0, 0, 0, 0, 0);

        RoutingResponse response = service.route(routingRequest(null, List.of(a, b)));

        // Every metric ties at 0 - deterministic tie-break falls through to workerId.
        assertThat(response.workerId()).isEqualTo(1L);
    }

    @Test
    void breaksIdenticalScoresDeterministicallyByWorkerId() {
        WorkerCandidate a = candidate(5L, 4, 2, 1000, 50, 50);
        WorkerCandidate b = candidate(2L, 4, 2, 1000, 50, 50);

        RoutingResponse first = service.route(routingRequest(null, List.of(a, b)));
        RoutingResponse second = service.route(routingRequest(null, List.of(b, a)));

        assertThat(first.workerId()).isEqualTo(2L);
        assertThat(second.workerId()).isEqualTo(2L);
    }

    @Test
    void rejectsRequestsWithNoWorkerCandidates() {
        RoutingRequest request = routingRequest(null, List.of());

        assertThatThrownBy(() -> service.route(request))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(422));
    }

    @Test
    void rejectsWhenRequiredProviderLeavesNoEligibleWorker() {
        WorkerCandidate ollama = candidate(1L, "OLLAMA", 0, 0, 0, 0, 0);

        RoutingRequest request = routingRequest(new RoutingHints(null, "VLLM"), List.of(ollama));

        assertThatThrownBy(() -> service.route(request))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(422));
    }

    @Test
    void filtersOutCandidatesThatDoNotMatchTheRequiredProvider() {
        WorkerCandidate ollama = candidate(1L, "OLLAMA", 5, 5, 2000, 90, 90);
        WorkerCandidate vllm = candidate(2L, "VLLM", 0, 0, 100, 10, 10);

        RoutingResponse response = service.route(
                routingRequest(new RoutingHints(null, "OLLAMA"), List.of(ollama, vllm)));

        assertThat(response.workerId()).isEqualTo(1L);
    }

    @Test
    void rejectsWhenGpuRequiredButNoCandidateHasAGpu() {
        WorkerCandidate cpuOnly = candidateWithoutGpu(1L, 0, 0, 100);

        RoutingRequest request = routingRequest(
                new RoutingHints(null, null, List.of(), true, null, null), List.of(cpuOnly));

        assertThatThrownBy(() -> service.route(request))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(422));
    }

    @Test
    void rejectsWhenPrivateDataLeavesNoEligibleWorker() {
        WorkerCandidate externalOnly = candidateWithModel(1L, external("OPENAI", "gpt-4o"));

        RoutingRequest request = routingRequest(privateData(), List.of(externalOnly));

        assertThatThrownBy(() -> service.route(request))
                .isInstanceOfSatisfying(RoutingRejectedException.class, e -> {
                    assertThat(e.getStatusCode().value()).isEqualTo(422);
                    assertThat(e.getCode()).isEqualTo("PRIVATE_DATA_NO_LOCAL_WORKER");
                    assertThat(e.nodeError().code()).isEqualTo("PRIVATE_DATA_NO_LOCAL_WORKER");
                });
    }

    @Test
    void excludesExternalOnlyWorkersWhenPrivateDataIsRequired() {
        WorkerCandidate externalOnly = candidateWithModel(1L, external("OPENAI", "gpt-4o"));
        WorkerCandidate localOnly = candidateWithModel(2L, local("OLLAMA", "qwen3"));

        RoutingResponse response = service.route(routingRequest(privateData(), List.of(externalOnly, localOnly)));

        assertThat(response.workerId()).isEqualTo(2L);
    }

    // --- Console runtime metrics (A1-I3) ------------------------------------------------------
    // Console now fills averageLatency (successful non-streaming Worker call, ms, last ~60s), throughput and errorCount;
    // a Worker without a sample in that window gets null. queueSize is not supported and always null.

    @Test
    void anUnmeasuredLatencyIsNeitherTreatedAsZeroNorExcluded() {
        // Same load otherwise. Scores: fast 0.593, unmeasured 0.773 (latency weight redistributed), slow 0.833.
        // Were null read as 0, the unmeasured Worker would score 0.567 and beat the fast one.
        WorkerCandidate fast = consoleCandidate(1L, new BigDecimal("100.000"));
        WorkerCandidate slow = consoleCandidate(2L, new BigDecimal("1000.000"));
        WorkerCandidate unmeasured = consoleCandidate(3L, null);

        assertThat(service.route(routingRequest(null, List.of(unmeasured, slow, fast))).workerId()).isEqualTo(1L);
        assertThat(service.route(routingRequest(null, List.of(slow, unmeasured))).workerId()).isEqualTo(3L);
    }

    @Test
    void anActualZeroLatencyIsAMeasurementNotAMissingValue() {
        WorkerCandidate zero = consoleCandidate(1L, BigDecimal.ZERO);
        WorkerCandidate unmeasured = consoleCandidate(2L, null);

        assertThat(service.route(routingRequest(null, List.of(unmeasured, zero))).workerId()).isEqualTo(1L);
    }

    @Test
    void routesOnTheRemainingMetricsWhenNoWorkerHasALatencySample() {
        // Right after a Console restart / failover, or once every sample has expired: all latencies are null.
        WorkerCandidate busier = withLoad(consoleCandidate(1L, null), 3);
        WorkerCandidate idle = withLoad(consoleCandidate(2L, null), 0);

        assertThat(service.route(routingRequest(null, List.of(busier, idle))).workerId()).isEqualTo(2L);
    }

    @Test
    void readsTheCandidateJsonConsoleSends() {
        String json = """
                {"workerId":7,"name":"w","models":[],"currentRequestCount":1,"queueSize":null,
                 "averageLatency":120.500,"throughput":0,"errorCount":null,"gpu":"g","gpuUsage":50,"vram":"v","vramUsage":50}
                """;

        WorkerCandidate candidate = tools.jackson.databind.json.JsonMapper.builder().build().readValue(json, WorkerCandidate.class);

        assertThat(candidate.averageLatency()).isEqualByComparingTo("120.5");
        assertThat(candidate.throughput()).isEqualByComparingTo("0");
        assertThat(candidate.errorCount()).isNull();
        assertThat(candidate.queueSize()).isNull();
    }

    private WorkerCandidate consoleCandidate(Long workerId, BigDecimal averageLatency) {
        return new WorkerCandidate(workerId, "worker-" + workerId, null, List.of(local("OLLAMA", "qwen3")), "OLLAMA",
                "SPRING_AI", "1.0.0",
                1, null, averageLatency, null, null,
                "cpu", BigDecimal.ZERO,
                "memory", BigDecimal.ZERO,
                "gpu", BigDecimal.valueOf(50),
                "vram", BigDecimal.valueOf(50));
    }

    private RoutingHints privateData() {
        return new RoutingHints(null, null, List.of(), null, null, true);
    }

    private ModelInfo local(String provider, String modelName) {
        return new ModelInfo(provider, modelName, ExecutionLocation.LOCAL);
    }

    private ModelInfo external(String provider, String modelName) {
        return new ModelInfo(provider, modelName, ExecutionLocation.EXTERNAL);
    }

    private WorkerCandidate candidate(Long workerId, int requestCount, int queueSize, int latencyMs,
                                       int gpuUsagePercent, int vramUsagePercent) {
        return candidate(workerId, "OLLAMA", requestCount, queueSize, latencyMs, gpuUsagePercent, vramUsagePercent);
    }

    private WorkerCandidate candidate(Long workerId, String provider, int requestCount, int queueSize,
                                       int latencyMs, int gpuUsagePercent, int vramUsagePercent) {
        return new WorkerCandidate(workerId, "worker-" + workerId, null, List.of(local(provider, "qwen3")), provider,
                "SPRING_AI", "1.0.0",
                requestCount, queueSize, BigDecimal.valueOf(latencyMs), BigDecimal.ZERO, 0L,
                "cpu", BigDecimal.ZERO,
                "memory", BigDecimal.ZERO,
                "gpu", BigDecimal.valueOf(gpuUsagePercent),
                "vram", BigDecimal.valueOf(vramUsagePercent));
    }

    private WorkerCandidate candidateWithoutGpu(Long workerId, int requestCount, int queueSize, int latencyMs) {
        return new WorkerCandidate(workerId, "worker-" + workerId, null, List.of(local("OLLAMA", "qwen3")), "OLLAMA",
                "SPRING_AI", "1.0.0",
                requestCount, queueSize, BigDecimal.valueOf(latencyMs), BigDecimal.ZERO, 0L,
                "cpu", BigDecimal.ZERO,
                "memory", BigDecimal.ZERO,
                null, null,
                null, null);
    }

    // As Console sends it today: no queueSize / averageLatency / throughput / errorCount.
    private WorkerCandidate cpuOnly(Long workerId, int requestCount, int cpuUsagePercent, int memoryUsagePercent) {
        return new WorkerCandidate(workerId, "worker-" + workerId, null, List.of(local("OLLAMA", "qwen3")), "OLLAMA",
                "OLLAMA", "0.6.0",
                requestCount, null, null, null, null,
                "cpu", BigDecimal.valueOf(cpuUsagePercent),
                "memory", BigDecimal.valueOf(memoryUsagePercent),
                null, null,
                null, null);
    }

    private WorkerCandidate unifiedMemory(Long workerId, int gpuUsagePercent, int memoryUsagePercent) {
        return new WorkerCandidate(workerId, "worker-" + workerId, null, List.of(local("OLLAMA", "qwen3")), "OLLAMA",
                "OLLAMA", "0.6.0",
                1, null, null, null, null,
                "Apple M3 Max", BigDecimal.valueOf(5),
                "64 GB", BigDecimal.valueOf(memoryUsagePercent),
                "Apple M3 Max", BigDecimal.valueOf(gpuUsagePercent),
                null, null);
    }

    private WorkerCandidate candidateWithModel(Long workerId, ModelInfo model) {
        return new WorkerCandidate(workerId, "worker-" + workerId, null, List.of(model), "OLLAMA",
                "SPRING_AI", "1.0.0",
                0, 0, BigDecimal.ZERO, BigDecimal.ZERO, 0L,
                "cpu", BigDecimal.ZERO,
                "memory", BigDecimal.ZERO,
                "gpu", BigDecimal.ZERO,
                "vram", BigDecimal.ZERO);
    }

    private WorkerCandidate withLoad(WorkerCandidate c, int requestCount) {
        return new WorkerCandidate(c.workerId(), c.name(), c.description(), c.models(), c.provider(),
                c.framework(), c.frameworkVersion(), requestCount, c.queueSize(), c.averageLatency(), c.throughput(),
                c.errorCount(), c.cpu(), c.cpuUsage(), c.memory(), c.memoryUsage(), c.gpu(), c.gpuUsage(), c.vram(),
                c.vramUsage());
    }

    // The external-penalty tests need non-LOCAL Workers to stay eligible: without a policy (AUTO)
    // this Router keeps LOCAL-only Workers only - see StaticDataRoutingPolicyTest.
    private RoutingRequest externalAllowed(List<WorkerCandidate> workers) {
        return new RoutingRequest(null, List.of(ChatMessage.user("hello")), null, null, List.of(), null, workers,
                null, null, DataRoutingPolicy.EXTERNAL_ALLOWED);
    }

    private RoutingRequest routingRequest(RoutingHints hints, List<WorkerCandidate> workers) {
        return new RoutingRequest(List.of(ChatMessage.user("hello")), null, hints, workers);
    }
}
