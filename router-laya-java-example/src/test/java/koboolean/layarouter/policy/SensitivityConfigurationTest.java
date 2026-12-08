package koboolean.layarouter.policy;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.enums.NodeCapability;
import com.inframesh.node.properties.NodeProperties;
import koboolean.layarouter.config.LayaConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Opt-in, the judge endpoint's trust boundary, and the schema capability only together with the checker. */
class SensitivityConfigurationTest {

    private static final RoutingRequest PLAIN = new RoutingRequest(List.of(ChatMessage.user("What is the capital of France?")), null, null);

    private static SensitivityProperties props(boolean enabled, String url, List<String> trusted, String model) {
        return new SensitivityProperties(enabled, url == null ? null : URI.create(url), trusted, model, Duration.ofSeconds(1), null, null, null);
    }

    private static NodeProperties node(NodeCapability... capabilities) {
        return new NodeProperties(UUID.randomUUID(), Set.of(capabilities));
    }

    @Test
    void offByDefaultEveryAutoRequestStaysUnknown() {
        SensitivityProperties defaults = new SensitivityProperties(false, null, null, null, null, null, null, null);
        assertThat(defaults.timeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(defaults.maxInputChars()).isEqualTo(12000);
        assertThat(defaults.toolResultPolicy()).isEqualTo(SensitivityProperties.ToolResultPolicy.LOCAL_ONLY);
        SensitivityChecker checker = new LayaConfiguration().sensitivityChecker(defaults, node());
        assertThat(checker.check(PLAIN)).isEqualTo(SensitivityVerdict.UNKNOWN);
    }

    @Test
    void theSchemaCapabilityNeedsTheChecker() {
        assertThatThrownBy(() -> new LayaConfiguration().sensitivityChecker(props(false, null, null, null),
                node(NodeCapability.ROUTING_RESPONSE_SCHEMA_SENSITIVITY))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ROUTING_RESPONSE_SCHEMA_SENSITIVITY");
        SensitivityChecker enabled = new LayaConfiguration().sensitivityChecker(props(true, "http://127.0.0.1:1", null, "gemma4:e4b"),
                node(NodeCapability.ROUTING_RESPONSE_SCHEMA_SENSITIVITY, NodeCapability.DIRECT_PROTOCOL_V2));
        assertThat(enabled).isInstanceOf(HybridSensitivityChecker.class);
        // The judge runtime is down: the request is UNKNOWN (fail closed), routing itself is not stopped.
        assertThat(enabled.check(PLAIN)).isEqualTo(SensitivityVerdict.UNKNOWN);
    }

    @Test
    void theJudgeEndpointMustBeLoopbackOrExplicitlyTrusted() {
        props(true, "http://localhost:11434", null, "m").validate();
        props(true, "http://[::1]:11434", null, "m").validate();
        props(true, "http://judge.internal:11434", List.of("judge.internal"), "m").validate();
        for (String untrusted : List.of("http://10.0.0.5:11434", "http://192.168.0.9:11434", "https://api.example.com", "http://judge.internal:11434")) {
            assertThatThrownBy(() -> props(true, untrusted, null, "m").validate()).as(untrusted).isInstanceOf(IllegalStateException.class);
        }
        for (String malformed : List.of("ftp://127.0.0.1", "http://user:pw@127.0.0.1:11434", "http://127.0.0.1:11434/?redirect=x")) {
            assertThatThrownBy(() -> props(true, malformed, null, "m").validate()).as(malformed).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> props(true, "http://127.0.0.1:11434", null, " ").validate()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> props(true, null, null, "m").validate()).isInstanceOf(IllegalStateException.class);
    }

    private static SensitivityProperties bind(Map<String, String> settings) {
        return new Binder(new MapConfigurationPropertySource(settings)).bindOrCreate("router.sensitivity", SensitivityProperties.class);
    }

    @Test
    void toolResultPolicyDefaultsToLocalOnlyAcceptsBothValuesAndRejectsOthers() {
        assertThat(bind(Map.of("router.sensitivity.enabled", "true")).toolResultPolicy()).isEqualTo(SensitivityProperties.ToolResultPolicy.LOCAL_ONLY);
        assertThat(bind(Map.of("router.sensitivity.tool-result-policy", "LOCAL_ONLY")).toolResultPolicy()).isEqualTo(SensitivityProperties.ToolResultPolicy.LOCAL_ONLY);
        assertThat(bind(Map.of("router.sensitivity.tool-result-policy", "CLASSIFY")).toolResultPolicy()).isEqualTo(SensitivityProperties.ToolResultPolicy.CLASSIFY);
        assertThatThrownBy(() -> bind(Map.of("router.sensitivity.tool-result-policy", "ALLOW"))).isInstanceOf(BindException.class);
    }

    @Test
    void theCheckerUsesThePolicyAndOffStaysUnknownWithoutJudging() {
        RoutingRequest withToolResult = new RoutingRequest(List.of(ChatMessage.user("look up"),
                ChatMessage.assistant(null, List.of(new com.inframesh.node.dto.ToolCall("c1", "lookup", tools.jackson.databind.json.JsonMapper.shared().readTree("{}")))),
                ChatMessage.toolResult("c1", "{\"city\":\"Busan\"}")), null, null);
        // judge runtime unreachable: CLASSIFY would also end UNKNOWN, so the point here is that off / LOCAL_ONLY never need it
        SensitivityChecker localOnly = new LayaConfiguration().sensitivityChecker(props(true, "http://127.0.0.1:1", null, "m"), node());
        assertThat(localOnly.check(withToolResult)).isEqualTo(SensitivityVerdict.UNKNOWN);
        SensitivityChecker off = new LayaConfiguration().sensitivityChecker(new SensitivityProperties(false, null, null, null, null, null, null,
                SensitivityProperties.ToolResultPolicy.CLASSIFY), node());
        assertThat(off.check(withToolResult)).as("checker off: AUTO unchanged").isEqualTo(SensitivityVerdict.UNKNOWN);
        assertThat(off.check(PLAIN)).isEqualTo(SensitivityVerdict.UNKNOWN);
    }
}
