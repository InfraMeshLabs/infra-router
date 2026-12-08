package koboolean.layarouter.policy;

import com.inframesh.node.dto.router.RoutingRequest;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The part of a {@link RoutingRequest} that is user data, as one JSON document: messages (conversation, assistant tool calls with their
 * arguments, tool results), tool definitions (names, descriptions, parameter schemas) and the response format (name, description,
 * schema). The whole JSON is judged - nothing is picked out or dropped, so user-defined property names, custom schema keywords,
 * {@code enum} / {@code const} / {@code default} / {@code examples} and {@code $defs} are all in it. Routing metadata (Worker candidates,
 * load, hints, policy, identities) is not user data and is left out.
 */
public final class SensitivityInput {

    private static final JsonMapper JSON = JsonMapper.shared();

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
        return JSON.writeValueAsString(content);
    }
}
