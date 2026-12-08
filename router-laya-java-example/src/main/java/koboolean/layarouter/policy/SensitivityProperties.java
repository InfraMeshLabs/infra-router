package koboolean.layarouter.policy;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The {@code DataRoutingPolicy.AUTO} sensitivity checker ({@code router.sensitivity.*}). Off unless {@code enabled} is true: without it
 * every AUTO request stays on LOCAL-only Workers, exactly as before.
 *
 * @param enabled       turns the checker on (rules + a local model). Default false.
 * @param ollamaUrl     the judge runtime (Ollama). Only the operator sets it - nothing in a request can change it. Loopback, or a host
 *                      listed in {@code trustedHosts}; anything else fails startup.
 * @param trustedHosts  hosts, other than loopback, the operator trusts to receive the request content (exact names, e.g. an
 *                      internal judge host). A private IP is not trusted just for being private.
 * @param model         the judge model, e.g. {@code gemma4:e4b}. Required when enabled.
 * @param timeout       for one judge call; a timeout is UNKNOWN. Default 10s. No retry.
 * @param numCtx        context window asked of the runtime (Ollama {@code num_ctx}). Default 16384.
 * @param maxInputChars longest request content judged; longer content is UNKNOWN (never cut). Default 12000.
 * @param toolResultPolicy what a request carrying a tool result (a {@code TOOL} message, also earlier in the history) gets when no
 *                      pattern matches: {@link ToolResultPolicy#LOCAL_ONLY} (default) UNKNOWN without asking the model, or
 *                      {@link ToolResultPolicy#CLASSIFY} the model's judgment. An unknown value fails startup (binding).
 */
@ConfigurationProperties(prefix = "router.sensitivity")
public record SensitivityProperties(
        boolean enabled,
        URI ollamaUrl,
        List<String> trustedHosts,
        String model,
        Duration timeout,
        Integer numCtx,
        Integer maxInputChars,
        ToolResultPolicy toolResultPolicy
) {

    /** How a request with a tool result is judged when no pattern matched it. */
    public enum ToolResultPolicy {
        /** UNKNOWN - so LOCAL-only Workers, or SENSITIVITY_UNVERIFIED_NO_LOCAL_WORKER. The model is not asked. */
        LOCAL_ONLY,
        /** The local model judges it like any other content (known false negatives - see the module README). */
        CLASSIFY
    }

    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    public SensitivityProperties {
        trustedHosts = trustedHosts == null ? List.of() : List.copyOf(trustedHosts);
        timeout = timeout == null ? Duration.ofSeconds(10) : timeout;
        numCtx = numCtx == null ? 16384 : numCtx;
        maxInputChars = maxInputChars == null ? 12000 : maxInputChars;
        toolResultPolicy = toolResultPolicy == null ? ToolResultPolicy.LOCAL_ONLY : toolResultPolicy;
    }

    /** Fails startup on a judge endpoint the operator has not explicitly trusted, or on missing settings. */
    public void validate() {
        if (!enabled) {
            return;
        }
        if (model == null || model.isBlank()) {
            throw new IllegalStateException("router.sensitivity.model is required when router.sensitivity.enabled is true.");
        }
        if (ollamaUrl == null) {
            throw new IllegalStateException("router.sensitivity.ollama-url is required when router.sensitivity.enabled is true.");
        }
        String scheme = ollamaUrl.getScheme() == null ? "" : ollamaUrl.getScheme().toLowerCase(Locale.ROOT);
        String host = ollamaUrl.getHost() == null ? "" : ollamaUrl.getHost().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("http") || scheme.equals("https")) || host.isEmpty() || ollamaUrl.getRawUserInfo() != null
                || ollamaUrl.getRawQuery() != null || ollamaUrl.getRawFragment() != null) {
            throw new IllegalStateException("router.sensitivity.ollama-url must be a plain http(s) URL without user info, query or fragment.");
        }
        if (!LOOPBACK.contains(host) && trustedHosts.stream().noneMatch(trusted -> trusted.toLowerCase(Locale.ROOT).equals(host))) {
            throw new IllegalStateException("router.sensitivity.ollama-url host '" + host + "' is neither loopback nor listed in "
                    + "router.sensitivity.trusted-hosts - the request content would leave the trusted boundary.");
        }
        if (timeout.isNegative() || timeout.isZero() || numCtx < 512 || maxInputChars < 1) {
            throw new IllegalStateException("router.sensitivity timeout / num-ctx / max-input-chars are out of range.");
        }
    }
}
