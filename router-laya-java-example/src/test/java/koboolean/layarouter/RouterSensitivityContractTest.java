package koboolean.layarouter;

import com.sun.net.httpserver.HttpServer;
import koboolean.layarouter.laya.LayaTierClassifier;
import koboolean.layarouter.laya.TierDecision;
import koboolean.layarouter.laya.WorkerTier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * DIRECT contract with the AUTO checker on and off, over real HTTP (Laya mocked; the judge is a fake Ollama answering SENSITIVE when
 * the content mentions "Falcon" - an HTTP stand-in, not a real model).
 */
class RouterSensitivityContractTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String EXTERNAL_ONLY = """
            [{"workerId": 2, "name": "external", "provider": "OPENAI",
              "models": [{"provider": "OPENAI", "modelName": "qwen3:8b", "executionLocation": "EXTERNAL"}],
              "currentRequestCount": 0, "queueSize": 0, "averageLatency": 100}]""";
    private static final String SCHEMA = "{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":{\"name\":\"answer\",\"description\":\"%s\","
            + "\"schema\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}}}";

    static final AtomicInteger JUDGED = new AtomicInteger();
    static final HttpServer JUDGE = startJudge();

    @AfterAll
    static void stopJudge() {
        JUDGE.stop(0);
    }

    private static HttpServer startJudge() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/chat", exchange -> {
                JUDGED.incrementAndGet();
                String content = JSON.readTree(exchange.getRequestBody().readAllBytes()).at("/messages/1/content").asString();
                String classification = content.contains("Falcon") ? "SENSITIVE" : "NOT_SENSITIVE";
                byte[] body = JSON.writeValueAsString(Map.of("done", true, "done_reason", "stop", "prompt_eval_count", 400,
                        "message", Map.of("role", "assistant", "content", "{\"classification\":\"" + classification + "\"}"))).getBytes(StandardCharsets.UTF_8);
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

    static String request(String text, String responseFormat) {
        return "{\"messages\":[{\"role\":\"USER\",\"content\":\"" + text + "\"}],\"workers\":" + EXTERNAL_ONLY
                + ",\"dataRoutingPolicy\":\"AUTO\"" + (responseFormat == null ? "" : ",\"responseFormat\":" + responseFormat) + "}";
    }

    static HttpResponse<String> post(int port, String apiKey, String path, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Content-Type", "application/json")
                .header("X-Infra-Api-Key", apiKey).POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static JsonNode health(int port, String apiKey) throws Exception {
        return JSON.readTree(HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/health"))
                .header("X-Infra-Api-Key", apiKey).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
    }

    static String code(HttpResponse<String> response) {
        return JSON.readTree(response.body()).path("code").asString();
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
            "router.sensitivity.enabled=true", "router.sensitivity.model=gemma4:e4b",
            "infra.node.capabilities=ROUTING_RESPONSE_SCHEMA_SENSITIVITY,DIRECT_PROTOCOL_V2"})
    class CheckerEnabled {

        @DynamicPropertySource
        static void judge(DynamicPropertyRegistry registry) {
            registry.add("router.sensitivity.ollama-url", () -> "http://127.0.0.1:" + JUDGE.getAddress().getPort());
        }

        @LocalServerPort
        int port;
        @Value("${infra.node.api-key}")
        String apiKey;
        @MockitoBean
        LayaTierClassifier classifier;

        @BeforeEach
        void tier() {
            when(classifier.classify(any())).thenReturn(new TierDecision(WorkerTier.MEDIUM, Map.of()));
        }

        @Test
        void healthReportsTheSchemaCapabilityAndV2() throws Exception {
            assertThat(health(port, apiKey).path("capabilities").toString())
                    .contains("ROUTING_RESPONSE_SCHEMA_SENSITIVITY").contains("DIRECT_PROTOCOL_V2");
        }

        @Test
        void v1AutoRequestJudgedNotSensitiveMayUseAnExternalWorker() throws Exception {
            HttpResponse<String> response = post(port, apiKey, "/api/v1/route", request("What is the capital of France?", null));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(JSON.readTree(response.body()).path("workerId").asLong()).isEqualTo(2L);
        }

        @Test
        void ruleMatchRefusesWithoutAskingTheModel() throws Exception {
            int before = JUDGED.get();
            HttpResponse<String> response = post(port, apiKey, "/api/v1/route", request("call me at 010-1234-5678", null));
            assertThat(response.statusCode()).isEqualTo(422);
            assertThat(code(response)).isEqualTo("SENSITIVE_DATA_NO_LOCAL_WORKER");
            assertThat(JUDGED.get()).isEqualTo(before);
        }

        @Test
        void v2SchemaIsJudgedWithTheMessages() throws Exception {
            HttpResponse<String> sensitive = post(port, apiKey, "/api/v2/route", request("Which city?", SCHEMA.formatted("Project Falcon launch city")));
            assertThat(sensitive.statusCode()).isEqualTo(422);
            assertThat(code(sensitive)).isEqualTo("SENSITIVE_DATA_NO_LOCAL_WORKER");

            HttpResponse<String> plain = post(port, apiKey, "/api/v2/route", request("Which city?", SCHEMA.formatted("A city name")));
            assertThat(plain.statusCode()).as(plain.body()).isEqualTo(200);
            assertThat(JSON.readTree(plain.body()).path("workerId").asLong()).isEqualTo(2L);
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    class CheckerDisabled {

        @LocalServerPort
        int port;
        @Value("${infra.node.api-key}")
        String apiKey;
        @MockitoBean
        LayaTierClassifier classifier;

        @Test
        void noCapabilityNoSchemaAndAutoStaysLocal() throws Exception {
            assertThat(health(port, apiKey).path("capabilities").toString()).doesNotContain("ROUTING_RESPONSE_SCHEMA_SENSITIVITY");

            HttpResponse<String> schema = post(port, apiKey, "/api/v2/route", request("Which city?", SCHEMA.formatted("A city name")));
            assertThat(schema.statusCode()).isEqualTo(422);
            assertThat(code(schema)).isEqualTo("UNSUPPORTED_RESPONSE_FORMAT");

            int before = JUDGED.get();
            HttpResponse<String> auto = post(port, apiKey, "/api/v1/route", request("What is the capital of France?", null));
            assertThat(auto.statusCode()).isEqualTo(422);
            assertThat(code(auto)).isEqualTo("SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER");
            assertThat(JUDGED.get()).as("nothing sent to a judge while off").isEqualTo(before);
        }
    }
}
