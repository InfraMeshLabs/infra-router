package koboolean.layarouter.policy;

import com.inframesh.node.dto.router.RoutingRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The part of a {@link RoutingRequest} that is user data, as one JSON document: messages (conversation, assistant tool calls with their
 * arguments, tool results), tool definitions (names, descriptions, parameter schemas) and the response format (name, description,
 * schema). The whole JSON is judged - nothing is picked out or dropped, so user-defined property names, custom schema keywords,
 * {@code enum} / {@code const} / {@code default} / {@code examples} and {@code $defs} are all in it. Routing metadata (Worker candidates,
 * load, hints, policy, identities) is not user data and is left out.
 * <p>
 * A string that holds a JSON object or array (a tool result, string tool-call arguments) is kept verbatim and also given decoded, as
 * {@code {"encoded": <the string>, "decoded": <its JSON>}}: escaped text ({@code \"}, {@code \\uXXXX} - e.g. Python's default
 * {@code json.dumps}) is then readable by the patterns and the model. Nothing is dropped; a string that is not valid JSON stays as it
 * is. Encoded JSON nested deeper than {@value #MAX_DEPTH} levels cannot be shown decoded, so the request is not judged (UNKNOWN).
 * This copy exists only for judging - the request forwarded to the Worker is untouched.
 */
public final class SensitivityInput {

    private static final JsonMapper JSON = JsonMapper.shared();
    static final int MAX_DEPTH = 3;

    private SensitivityInput() {
    }

    /** @return the JSON to judge, or null when there is nothing to judge (no request / no messages) - the caller treats that as UNKNOWN */
    public static String of(RoutingRequest request) {
        if (request == null || request.messages() == null || request.messages().isEmpty()) {
            return null;
        }
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("messages", request.messages());
        if (request.tools() != null && !request.tools().isEmpty()) {
            content.put("tools", request.tools());
        }
        if (request.responseFormat() != null) {
            content.put("responseFormat", request.responseFormat());
        }
        try {
            return JSON.writeValueAsString(expand(JSON.valueToTree(content), 0));
        } catch (TooDeep e) {
            return null;
        }
    }

    private static JsonNode expand(JsonNode node, int depth) {
        if (node.isObject()) {
            ObjectNode out = JSON.createObjectNode();
            node.properties().forEach(entry -> out.set(entry.getKey(), expand(entry.getValue(), depth)));
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = JSON.createArrayNode();
            node.forEach(item -> out.add(expand(item, depth)));
            return out;
        }
        JsonNode decoded = node.isString() ? parseJson(node.asString()) : null;
        if (decoded == null) {
            return node;
        }
        if (depth >= MAX_DEPTH) {
            throw new TooDeep();
        }
        ObjectNode both = JSON.createObjectNode();
        both.set("encoded", node);
        both.set("decoded", expand(decoded, depth + 1));
        return both;
    }

    private static JsonNode parseJson(String text) {
        String trimmed = text.strip();
        if (!(trimmed.startsWith("{") || trimmed.startsWith("["))) {
            return null;
        }
        try {
            JsonNode parsed = JSON.readTree(trimmed);
            return parsed.isObject() || parsed.isArray() ? parsed : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    private static final class TooDeep extends RuntimeException {
        TooDeep() {
            super(null, null, false, false);
        }
    }
}
