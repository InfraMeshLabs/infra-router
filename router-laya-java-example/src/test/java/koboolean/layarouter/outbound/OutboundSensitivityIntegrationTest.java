package koboolean.layarouter.outbound;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.router.ModelInfo;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.router.WorkerCandidate;
import com.inframesh.node.enums.DataRoutingPolicy;
import com.inframesh.node.enums.ExecutionLocation;
import com.inframesh.node.enums.NodeMessageType;
import com.sun.net.httpserver.HttpServer;
import koboolean.layarouter.laya.LayaTierClassifier;
import koboolean.layarouter.laya.TierDecision;
import koboolean.layarouter.laya.WorkerTier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * OUTBOUND over a real socket (fake Console, Laya mocked, fake judge answering SENSITIVE for "Falcon" - HTTP stand-ins): HEALTH reports
 * the schema capability only with the checker on, and the SDK's guard refuses a schema without it. OUTBOUND needs no DIRECT_PROTOCOL_V2.
 */
class OutboundSensitivityIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final WorkerCandidate EXTERNAL = new WorkerCandidate(2L, "worker-2", null,
            List.of(new ModelInfo("OPENAI", "qwen3:8b", ExecutionLocation.EXTERNAL)), "OPENAI", null, null,
            0, 0, null, null, null, null, null, null, null, null, null, null, null);
    static final HttpServer JUDGE = startJudge();

    @AfterAll
    static void stopJudge() {
        JUDGE.stop(0);
    }

    private static HttpServer startJudge() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/chat", exchange -> {
                String content = JSON.readTree(exchange.getRequestBody().readAllBytes()).at("/messages/1/content").asString();
                byte[] body = JSON.writeValueAsString(Map.of("done", true, "done_reason", "stop", "prompt_eval_count", 400, "message",
                        Map.of("content", "{\"classification\":\"" + (content.contains("Falcon") ? "SENSITIVE" : "NOT_SENSITIVE") + "\"}")))
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static FakeConsoleServer console() {
        try {
            return new FakeConsoleServer();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void outbound(DynamicPropertyRegistry registry, FakeConsoleServer console, UUID nodeId) {
        registry.add("inframesh.node.connection-mode", () -> "OUTBOUND");
        registry.add("inframesh.node.console-url", console::baseUrl);
        registry.add("inframesh.node.node-id", nodeId::toString);
        registry.add("inframesh.node.credential", () -> "router-test-credential");
        registry.add("inframesh.node.outbound.heartbeat-interval", () -> "30s");
        registry.add("inframesh.node.outbound.health-interval", () -> "200ms");
    }

    static String requestFrame(UUID nodeId, String requestId, String text, String schemaDescription) {
        ResponseFormat format = ResponseFormat.jsonSchema("answer", JSON.readTree("{\"type\":\"object\",\"description\":\""
                + schemaDescription + "\",\"properties\":{\"city\":{\"type\":\"string\"}}}"), false);
        RoutingRequest request = new RoutingRequest(null, List.of(ChatMessage.user(text)), null, null, List.of(), null, List.of(EXTERNAL),
                null, null, DataRoutingPolicy.AUTO, format);
        return JSON.writeValueAsString(new NodeEnvelope<>(UUID.randomUUID().toString(), NodeMessageType.REQUEST, nodeId, Instant.now(), requestId, request));
    }

    static JsonNode await(FakeConsoleServer console, String type, String requestId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            String frame = console.awaitTextFrame(1);
            if (frame == null) {
                continue;
            }
            JsonNode envelope = JSON.readTree(frame);
            if (type.equals(envelope.path("type").asString()) && (requestId == null || requestId.equals(envelope.path("requestId").asString()))) {
                return envelope;
            }
        }
        throw new AssertionError("Timed out waiting for " + type + " " + requestId);
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "router.sensitivity.enabled=true", "router.sensitivity.model=gemma4:e4b",
            "infra.node.capabilities=ROUTING_RESPONSE_SCHEMA_SENSITIVITY"})
    class CheckerEnabled {

        static final FakeConsoleServer CONSOLE = console();
        static final UUID NODE = UUID.fromString("3a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");

        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry registry) {
            outbound(registry, CONSOLE, NODE);
            registry.add("router.sensitivity.ollama-url", () -> "http://127.0.0.1:" + JUDGE.getAddress().getPort());
        }

        @AfterAll
        static void close() throws IOException {
            CONSOLE.close();
        }

        @MockitoBean
        LayaTierClassifier classifier;

        @BeforeEach
        void tier() {
            when(classifier.classify(any())).thenReturn(new TierDecision(WorkerTier.MEDIUM, Map.of()));
        }

        @Test
        void healthReportsTheCapabilityAndSchemaRequestsAreJudged() throws Exception {
            assertThat(await(CONSOLE, "HEALTH", null).path("payload").path("capabilities").toString()).contains("ROUTING_RESPONSE_SCHEMA_SENSITIVITY");

            CONSOLE.sendTextFrame(requestFrame(NODE, "plain", "Which city?", "a city"));
            assertThat(await(CONSOLE, "RESPONSE", "plain").path("payload").path("workerId").asLong()).isEqualTo(2L);

            CONSOLE.sendTextFrame(requestFrame(NODE, "secret", "Which city?", "Project Falcon launch site"));
            assertThat(await(CONSOLE, "ERROR", "secret").path("payload").path("code").asString()).isEqualTo("SENSITIVE_DATA_NO_LOCAL_WORKER");
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
    class CheckerDisabled {

        static final FakeConsoleServer CONSOLE = console();
        static final UUID NODE = UUID.fromString("4b2c3d4e-5f6a-4b7c-9d8e-0f1a2b3c4d5e");

        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry registry) {
            outbound(registry, CONSOLE, NODE);
        }

        @AfterAll
        static void close() throws IOException {
            CONSOLE.close();
        }

        @MockitoBean
        LayaTierClassifier classifier;

        @Test
        void noCapabilityAndTheSdkGuardRefusesASchema() throws Exception {
            assertThat(await(CONSOLE, "HEALTH", null).path("payload").path("capabilities").toString()).doesNotContain("ROUTING_RESPONSE_SCHEMA_SENSITIVITY");
            CONSOLE.sendTextFrame(requestFrame(NODE, "schema", "Which city?", "a city"));
            assertThat(await(CONSOLE, "ERROR", "schema").path("payload").path("code").asString()).isEqualTo("UNSUPPORTED_RESPONSE_FORMAT");
        }
    }
}
