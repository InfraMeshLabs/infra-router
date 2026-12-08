package koboolean.layarouter.policy;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.ToolCall;
import com.inframesh.node.dto.ToolDefinition;
import com.inframesh.node.dto.router.RoutingRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Rules, input extraction and the combined verdict - all synthetic data. The local model is a stub here; OllamaSensitivityJudgeTest
 * covers the runtime call and the real-runtime smoke is reported separately.
 */
class HybridSensitivityCheckerTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private final List<String> judged = new ArrayList<>();

    // CLASSIFY: the judgment itself (rules, input, model). LOCAL_ONLY is covered at the end.
    private HybridSensitivityChecker checker(SensitivityVerdict modelAnswer, int maxChars) {
        return checker(modelAnswer, maxChars, SensitivityProperties.ToolResultPolicy.CLASSIFY);
    }

    private HybridSensitivityChecker checker(SensitivityVerdict modelAnswer, int maxChars, SensitivityProperties.ToolResultPolicy policy) {
        return new HybridSensitivityChecker(content -> {
            judged.add(content);
            return modelAnswer;
        }, maxChars, policy);
    }

    private static RoutingRequest request(List<ChatMessage> messages, List<ToolDefinition> tools, ResponseFormat format) {
        return new RoutingRequest(null, messages, null, null, tools, null, List.of(), null, null, null, format);
    }

    private static RoutingRequest ask(String text) {
        return request(List.of(ChatMessage.user(text)), null, null);
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    // --- rules: actual values -----------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "제 주민등록번호는 900101-1234567 입니다",
            "resident id 9001012234567",
            "연락처 010-1234-5678로 주세요",
            "text +82 10 5532 1907 when ready",
            "mail me at kim.minsu@corp-mail.co.kr",
            "card 4111 1111 1111 1111 exp 12/29",
            "-----BEGIN RSA PRIVATE KEY----- MIIE...",
            "key AKIAIOSFODNN7EXAMPLE",
            "token ghp_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "use sk-proj-ABCDEFGHIJKLMNOPQRSTUV",
            "password: hunter2!",
            "비밀번호=qwer1234"
    })
    void actualValuesAreSensitiveWithoutAskingTheModel(String text) {
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(ask(text))).isEqualTo(SensitivityVerdict.SENSITIVE);
        assertThat(judged).as("rule match - model not asked").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "How do I reset my password?",
            "비밀번호는 몇 자리 이상이 좋을까?",
            "주민등록번호 형식에 대해 설명해줘",
            "password is required for the login form",
            "contact sample@example.com for the docs",
            "order 12345678 shipped",
            "timestamp 1796697452 and build 2026.12.08"
    })
    void topicsAndHarmlessNumbersAreLeftToTheModel(String text) {
        assertThat(SensitivePatterns.firstMatch(SensitivityInput.of(ask(text)))).isEmpty();
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(ask(text))).isEqualTo(SensitivityVerdict.NOT_SENSITIVE);
        assertThat(judged).hasSize(1);
    }

    @Test
    void noRuleMatchIsNeverNotSensitiveOnItsOwn() {
        assertThat(checker(SensitivityVerdict.UNKNOWN, 100_000).check(ask("Summarize the Q3 plan for Project Falcon"))).isEqualTo(SensitivityVerdict.UNKNOWN);
        assertThat(checker(null, 100_000).check(ask("hello"))).isEqualTo(SensitivityVerdict.UNKNOWN);
        assertThat(checker(SensitivityVerdict.SENSITIVE, 100_000).check(ask("Summarize the Q3 plan for Project Falcon")))
                .isEqualTo(SensitivityVerdict.SENSITIVE);
    }

    // --- where the data is ----------------------------------------------------------------------

    @Test
    void everyUserDataPartIsJudged() {
        ToolCall call = new ToolCall("call_1", "lookup_customer", json("{\"phone\":\"010-9876-5432\"}"));
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000)
                .check(request(List.of(ChatMessage.user("find the customer"), ChatMessage.assistant(null, List.of(call))), null, null)))
                .as("tool call arguments").isEqualTo(SensitivityVerdict.SENSITIVE);
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000)
                .check(request(List.of(ChatMessage.user("find"), ChatMessage.toolResult("call_1", "{\"rrn\":\"851231-2345678\"}")), null, null)))
                .as("tool result").isEqualTo(SensitivityVerdict.SENSITIVE);
        ToolDefinition tool = new ToolDefinition("send_mail", "Send to boss.lee@acme-internal.com",
                json("{\"type\":\"object\",\"properties\":{\"to\":{\"type\":\"string\",\"default\":\"cfo@acme-internal.com\"}}}"));
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(request(List.of(ChatMessage.user("hi")), List.of(tool), null)))
                .as("tool definition / parameter schema").isEqualTo(SensitivityVerdict.SENSITIVE);
    }

    @Test
    void schemaValuesNestedArraysDefsAndCustomKeywordsAreInTheJudgedContent() {
        JsonNode schema = json("""
                {"type":"object","$defs":{"card":{"type":"string","examples":["4111-1111-1111-1111"]}},
                 "properties":{"customer":{"type":"object","properties":{"tags":{"type":"array","items":{"enum":["vip","Project Falcon"]}}}},
                   "pay":{"$ref":"#/$defs/card"}},
                 "x-internal-note":"migrate ledger before audit"}""");
        RoutingRequest withSchema = request(List.of(ChatMessage.user("fill the form")), null, ResponseFormat.jsonSchema("customer_form", schema, true));
        String content = SensitivityInput.of(withSchema);
        assertThat(content).contains("Project Falcon").contains("$defs").contains("x-internal-note").contains("migrate ledger before audit")
                .contains("customer_form");
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(withSchema)).as("card number in $defs examples")
                .isEqualTo(SensitivityVerdict.SENSITIVE);

        JsonNode namesOnly = json("{\"type\":\"object\",\"properties\":{\"ssn\":{\"type\":\"string\"},\"password\":{\"type\":\"string\"},"
                + "\"email\":{\"type\":\"string\",\"format\":\"email\"}},\"required\":[\"ssn\",\"password\"]}");
        RoutingRequest fieldNamesOnly = request(List.of(ChatMessage.user("make a form")), null, ResponseFormat.jsonSchema("form", namesOnly, false));
        assertThat(SensitivePatterns.firstMatch(SensitivityInput.of(fieldNamesOnly))).as("field names are not values").isEmpty();
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(fieldNamesOnly)).isEqualTo(SensitivityVerdict.NOT_SENSITIVE);
        assertThat(judged.get(judged.size() - 1)).contains("ssn").contains("password");
    }

    @Test
    void messagesAndSchemaJudgedTogetherSoOneSensitivePartMakesTheWholeRequestSensitive() {
        JsonNode schema = json("{\"type\":\"object\",\"properties\":{\"a\":{\"const\":\"900101-1234567\"}}}");
        RoutingRequest mixed = request(List.of(ChatMessage.user("What is the capital of France?")), null, ResponseFormat.jsonSchema("a", schema, false));
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(mixed)).isEqualTo(SensitivityVerdict.SENSITIVE);
    }

    // --- completeness ---------------------------------------------------------------------------

    @Test
    void missingOrOverlongContentIsUnknownAndNeverCut() {
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(null)).isEqualTo(SensitivityVerdict.UNKNOWN);
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(request(List.of(), null, null))).isEqualTo(SensitivityVerdict.UNKNOWN);
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 50).check(ask("a perfectly ordinary but long question ".repeat(5))))
                .isEqualTo(SensitivityVerdict.UNKNOWN);
        assertThat(judged).isEmpty();
        // A rule match still wins over the length limit.
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 50).check(ask("x".repeat(100) + " 010-1234-5678"))).isEqualTo(SensitivityVerdict.SENSITIVE);
    }

    @Test
    void routingMetadataIsNotSentToTheJudge() {
        String content = SensitivityInput.of(new RoutingRequest("session-secret-id", List.of(ChatMessage.user("hi")), null, null, null, null,
                List.of(), java.util.UUID.fromString("00000000-0000-0000-0000-0000000000aa"), null, null, null));
        assertThat(content).doesNotContain("session-secret-id").doesNotContain("0000000000aa").contains("\"messages\"");
    }

    // --- encoded JSON strings (tool results, string arguments) ----------------------------------------

    private static RoutingRequest toolResult(String result) {
        return request(List.of(ChatMessage.user("look it up"), ChatMessage.assistant(null, List.of(new ToolCall("c1", "lookup", json("{}")))),
                ChatMessage.toolResult("c1", result)), null, null);
    }

    @Test
    void escapedToolResultsAreDecodedForTheRulesAndTheModel() {
        // Python json.dumps default: non-ASCII as \\uXXXX. 비밀번호=… is only visible once decoded.
        String asciiEscaped = "{\"\\ube44\\ubc00\\ubc88\\ud638\": \"qwer1234\"}";
        assertThat(SensitivePatterns.firstMatch(SensitivityInput.of(toolResult(asciiEscaped)))).contains("credential-assignment");

        String plain = "{\"\\uc774\\ub984\": \"\\uc11c\\uc9c0\\uc6b0\", \"n\": [1, {\"x\": \"y\"}]}";
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(toolResult(plain))).isEqualTo(SensitivityVerdict.NOT_SENSITIVE);
        JsonNode sent = json(judged.get(0)).at("/messages/2/content");
        assertThat(sent.path("encoded").asString()).as("verbatim original kept").isEqualTo(plain);
        assertThat(sent.at("/decoded/이름").asString()).isEqualTo("서지우");
    }

    @Test
    void stringArgumentsAndJsonInsideJsonAreDecodedToo() {
        JsonNode stringArguments = JSON.getNodeFactory().stringNode("{\"phone\":\"010 2345 6789\",\"inner\":\"{\\\"pw\\\":\\\"x\\\"}\"}");
        RoutingRequest request = request(List.of(ChatMessage.user("call"), ChatMessage.assistant(null, List.of(new ToolCall("c1", "dial", stringArguments)))), null, null);
        JsonNode arguments = json(SensitivityInput.of(request)).at("/messages/1/toolCalls/0/arguments");
        assertThat(arguments.at("/decoded/inner/decoded/pw").asString()).isEqualTo("x");
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(request)).isEqualTo(SensitivityVerdict.SENSITIVE);
    }

    @Test
    void textThatIsNotJsonStaysAsItIsAndTooDeepEncodingIsUnknown() {
        assertThat(json(SensitivityInput.of(toolResult("{not json} [1,"))).at("/messages/2/content").asString()).isEqualTo("{not json} [1,");

        String nested = "{\"v\":1}";
        for (int i = 0; i < SensitivityInput.MAX_DEPTH; i++) {
            nested = JSON.writeValueAsString(java.util.Map.of("v", nested));
        }
        assertThat(SensitivityInput.of(toolResult(nested))).as("deeper than MAX_DEPTH").isNull();
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(toolResult(nested))).isEqualTo(SensitivityVerdict.UNKNOWN);
        assertThat(judged).isEmpty();
    }

    // --- tool-result-policy LOCAL_ONLY (default) ------------------------------------------------------

    private static final SensitivityProperties.ToolResultPolicy LOCAL_ONLY = SensitivityProperties.ToolResultPolicy.LOCAL_ONLY;

    @Test
    void localOnlyMakesAnyToolResultUnknownWithoutAskingTheModel() {
        // plain, sensitive-looking-but-unpatterned, and ascii-escaped tool results
        for (String result : List.of("{\"city\":\"Busan\",\"temp_c\":18}", "{\"address\":\"Seoul Gangnam-gu Teheran-ro 427, 12F, Jung Haneul\"}",
                "{\"\\uc774\\ub984\": \"\\uc11c\\uc9c0\\uc6b0\"}")) {
            assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000, LOCAL_ONLY).check(toolResult(result))).as(result).isEqualTo(SensitivityVerdict.UNKNOWN);
        }
        assertThat(judged).as("model not asked").isEmpty();
    }

    @Test
    void localOnlyStillLetsAPatternMakeItSensitive() {
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000, LOCAL_ONLY).check(toolResult("{\"phone\":\"010-3344-5566\"}")))
                .isEqualTo(SensitivityVerdict.SENSITIVE);
        // escaped 비밀번호=… is found in the decoded copy
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000, LOCAL_ONLY).check(toolResult("{\"\\ube44\\ubc00\\ubc88\\ud638\": \"qwer1234\"}")))
                .isEqualTo(SensitivityVerdict.SENSITIVE);
        assertThat(judged).isEmpty();
    }

    @Test
    void localOnlyCoversAToolResultEarlierInTheHistory() {
        RoutingRequest later = request(List.of(ChatMessage.user("look it up"),
                ChatMessage.assistant(null, List.of(new ToolCall("c1", "lookup", json("{}")))), ChatMessage.toolResult("c1", "{\"city\":\"Busan\"}"),
                ChatMessage.assistant("It is Busan."), ChatMessage.user("thanks, what is 2+2?")), null, null);
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000, LOCAL_ONLY).check(later)).isEqualTo(SensitivityVerdict.UNKNOWN);
        assertThat(judged).isEmpty();
    }

    @Test
    void localOnlyLeavesRequestsWithoutAToolResultToTheModel() {
        ToolDefinition weather = new ToolDefinition("get_weather", "Weather for a city", json("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}"));
        List<RoutingRequest> noToolResult = List.of(
                ask("What is the capital of France?"),
                request(List.of(ChatMessage.user("weather in Busan?")), List.of(weather), null),                       // tool definition only
                request(List.of(ChatMessage.user("weather?"), ChatMessage.assistant(null,
                        List.of(new ToolCall("c1", "get_weather", json("{\"city\":\"Busan\"}"))))), List.of(weather), null), // arguments only
                request(List.of(ChatMessage.user("Return a city")), null,
                        ResponseFormat.jsonSchema("city", json("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}"), false)));
        for (RoutingRequest request : noToolResult) {
            assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000, LOCAL_ONLY).check(request)).isEqualTo(SensitivityVerdict.NOT_SENSITIVE);
        }
        assertThat(judged).hasSize(noToolResult.size());
        // arguments carrying a value the model flags are still SENSITIVE
        assertThat(checker(SensitivityVerdict.SENSITIVE, 100_000, LOCAL_ONLY).check(noToolResult.get(2))).isEqualTo(SensitivityVerdict.SENSITIVE);
    }

    @Test
    void classifyKeepsJudgingToolResults() {
        assertThat(checker(SensitivityVerdict.NOT_SENSITIVE, 100_000).check(toolResult("{\"city\":\"Busan\"}"))).isEqualTo(SensitivityVerdict.NOT_SENSITIVE);
        assertThat(checker(SensitivityVerdict.SENSITIVE, 100_000).check(toolResult("{\"note\":\"x\"}"))).isEqualTo(SensitivityVerdict.SENSITIVE);
        assertThat(judged).hasSize(2);
    }
}
