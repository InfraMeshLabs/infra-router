package koboolean.layarouter.policy;

import com.inframesh.node.dto.router.RoutingRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.function.Function;

/**
 * The AUTO sensitivity checker this Router ships (off unless {@code router.sensitivity.enabled}): the whole user-data part of the
 * request ({@link SensitivityInput}) is checked once, so the result covers every part together (SENSITIVE &gt; UNKNOWN &gt; NOT_SENSITIVE).
 * <ol>
 *     <li>Nothing to judge (no content) - UNKNOWN.</li>
 *     <li>A representative pattern of actual personal data or a credential ({@link SensitivePatterns}) - SENSITIVE, the model is not
 *     asked and cannot overrule it.</li>
 *     <li>Content longer than {@code max-input-chars} - UNKNOWN (never cut to fit).</li>
 *     <li>Otherwise the local model decides ({@link OllamaSensitivityJudge}); any failure is UNKNOWN.</li>
 * </ol>
 * No pattern match is never NOT_SENSITIVE on its own. A NOT_SENSITIVE from the model lets {@link DataRoutingGuard} offer non-LOCAL
 * Workers; it is a best-effort judgment and can be wrong (a false negative), which is different from the fail-closed handling of a
 * failure.
 */
public class HybridSensitivityChecker implements SensitivityChecker {

    private static final Logger log = LoggerFactory.getLogger(HybridSensitivityChecker.class);

    private final Function<String, SensitivityVerdict> judge;
    private final int maxInputChars;

    public HybridSensitivityChecker(Function<String, SensitivityVerdict> judge, int maxInputChars) {
        this.judge = judge;
        this.maxInputChars = maxInputChars;
    }

    @Override
    public SensitivityVerdict check(RoutingRequest request) {
        String content = SensitivityInput.of(request);
        if (content == null) {
            return SensitivityVerdict.UNKNOWN;
        }
        Optional<String> rule = SensitivePatterns.firstMatch(content);
        if (rule.isPresent()) {
            log.info("event=sensitivity_rule_match rule={}", rule.get());
            return SensitivityVerdict.SENSITIVE;
        }
        if (content.length() > maxInputChars) {
            log.warn("event=sensitivity_judge_skipped reason=input_too_long length={} max={}", content.length(), maxInputChars);
            return SensitivityVerdict.UNKNOWN;
        }
        SensitivityVerdict verdict = judge.apply(content);
        return verdict == null ? SensitivityVerdict.UNKNOWN : verdict;
    }
}
