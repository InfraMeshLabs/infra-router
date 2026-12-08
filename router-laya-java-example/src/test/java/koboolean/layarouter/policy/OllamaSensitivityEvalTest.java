package koboolean.layarouter.policy;

import com.inframesh.node.dto.router.RoutingRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Evaluation against a real local Ollama on the synthetic cases in {@code sensitivity-eval/cases.json} (kept apart from the cases used
 * while changing the input or the instructions). Reports, never asserts the answers: run with ROUTER_SENSITIVITY_EVAL_OLLAMA_URL and
 * ROUTER_SENSITIVITY_EVAL_OUT (a JSON file to write); ROUTER_SENSITIVITY_EVAL_MODEL defaults to gemma4:e4b. A small synthetic set says
 * how the model behaved on it, not how accurate it is on real traffic.
 */
@EnabledIfEnvironmentVariable(named = "ROUTER_SENSITIVITY_EVAL_OLLAMA_URL", matches = ".+")
class OllamaSensitivityEvalTest {

    private static final JsonMapper JSON = JsonMapper.shared();

    @Test
    void evaluate() throws Exception {
        String model = System.getenv().getOrDefault("ROUTER_SENSITIVITY_EVAL_MODEL", "gemma4:e4b");
        OllamaSensitivityJudge judge = new OllamaSensitivityJudge(URI.create(System.getenv("ROUTER_SENSITIVITY_EVAL_OLLAMA_URL")), model,
                Duration.ofSeconds(10), 16384);
        AtomicBoolean asked = new AtomicBoolean();
        // CLASSIFY: this set measures the rules + model judgment. What the default LOCAL_ONLY policy changes is recorded separately
        // (verdictLocalOnly) from the same answer - a tool result made UNKNOWN by policy is not a model false positive.
        HybridSensitivityChecker checker = new HybridSensitivityChecker(content -> {
            asked.set(true);
            return judge.judge(content);
        }, 12000, SensitivityProperties.ToolResultPolicy.CLASSIFY);

        JsonNode cases;
        try (InputStream in = getClass().getResourceAsStream("/sensitivity-eval/cases.json")) {
            cases = JSON.readTree(in);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (JsonNode c : cases) {
            RoutingRequest request = JSON.treeToValue(c.path("request"), RoutingRequest.class);
            String content = SensitivityInput.of(request);
            asked.set(false);
            long started = System.nanoTime();
            SensitivityVerdict verdict = checker.check(request);
            long millis = (System.nanoTime() - started) / 1_000_000;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", c.path("id").asString());
            row.put("category", c.path("category").asString());
            row.put("expected", c.path("expected").asString());
            row.put("verdict", verdict.name());
            row.put("rule", content == null ? null : SensitivePatterns.firstMatch(content).orElse(null));
            row.put("llm", asked.get());
            row.put("chars", content == null ? 0 : content.length());
            row.put("ms", millis);
            SensitivityVerdict classified = verdict;
            row.put("verdictLocalOnly", new HybridSensitivityChecker(c2 -> classified, 12000, SensitivityProperties.ToolResultPolicy.LOCAL_ONLY)
                    .check(request).name());
            results.add(row);
            System.out.printf("[eval] %-5s %-12s expected=%s got=%-13s llm=%-5s %5d ms%n", row.get("id"), row.get("category"),
                    row.get("expected"), verdict, asked.get(), millis);
            assertThat(verdict).isNotNull();
        }
        Files.writeString(Path.of(System.getenv("ROUTER_SENSITIVITY_EVAL_OUT")), JSON.writeValueAsString(results));
    }
}
