package koboolean.layarouter.policy;

import com.inframesh.node.dto.router.RoutingRequest;

/**
 * Judges whether a request's content is sensitive, for {@code DataRoutingPolicy.AUTO}.
 * <p>
 * Laya is not used for this: it judges what a text is about, not whether it holds an actual secret
 * (see "Sensitive data detection" in the root README). This Router ships {@link HybridSensitivityChecker}
 * (rules + a local model), off unless {@code router.sensitivity.enabled}; while off every AUTO request is
 * {@link SensitivityVerdict#UNKNOWN} and restricted to LOCAL-only Workers.
 * <p>
 * An implementation must run locally - the request content must never be sent to an external AI
 * to be judged - and should bound its own latency (throw on a timeout). Return
 * {@link SensitivityVerdict#NOT_SENSITIVE} only when confident; a thrown exception or a
 * {@code null} result counts as {@link SensitivityVerdict#UNKNOWN}.
 * <p>
 * {@code request.responseFormat()} (a JSON schema) is user data too. Console sends it only to a Router declaring
 * {@code ROUTING_RESPONSE_SCHEMA_SENSITIVITY}; declare that only when this checker judges the schema (names, descriptions,
 * property names, enum / const / default / examples values) as well as the messages.
 */
@FunctionalInterface
public interface SensitivityChecker {

    SensitivityVerdict check(RoutingRequest request);
}
