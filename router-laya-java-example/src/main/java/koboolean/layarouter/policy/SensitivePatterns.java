package koboolean.layarouter.policy;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Representative patterns of actual personal data and credentials - an actual value, not a topic or a field name. A match is
 * SENSITIVE and settles the request; no match proves nothing (contextual data - a name, a diagnosis, a contract amount - has no
 * pattern), so it never makes a request NOT_SENSITIVE. Applied to the {@link SensitivityInput} JSON, where numbers may appear without
 * quotes. Not every kind of personal data is covered.
 */
public final class SensitivePatterns {

    private record Rule(String name, Pattern pattern) {
    }

    private static final List<Rule> RULES = List.of(
            // Korean resident registration number: YYMMDD-GNNNNNN (hyphen optional, also as a bare JSON number).
            new Rule("kr-resident-registration-number", Pattern.compile("(?<!\\d)\\d{2}(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])-?[1-4]\\d{6}(?!\\d)")),
            // Korean mobile number, domestic (010-…) or international (+82 10 …).
            new Rule("kr-mobile-number", Pattern.compile("(?<![\\d+])(?:\\+82[- .]?|0)1[016789][- .]?\\d{3,4}[- .]?\\d{4}(?!\\d)")),
            new Rule("private-key", Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----")),
            new Rule("aws-access-key", Pattern.compile("(?<![A-Z0-9])(AKIA|ASIA)[0-9A-Z]{16}(?![A-Z0-9])")),
            new Rule("github-token", Pattern.compile("(?<![A-Za-z0-9])(gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{40,})")),
            new Rule("api-secret-key", Pattern.compile("(?<![A-Za-z0-9])sk-[A-Za-z0-9_-]{20,}")),
            new Rule("slack-token", Pattern.compile("(?<![A-Za-z0-9])xox[abprs]-[A-Za-z0-9-]{10,}")),
            new Rule("jwt", Pattern.compile("eyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}")),
            // A credential-like key followed by an actual value (key: value / key=value / "key":"value"). A schema property such as
            // "password":{"type":"string"} is not a value; neither is "password is required".
            new Rule("credential-assignment", Pattern.compile(
                    "(?i)(password|passwd|pwd|passcode|secret|api[_-]?key|access[_-]?token|비밀번호|패스워드)(\\\\?\")?\\s*[:=]\\s*(\\\\?\")?(?![{\\[\\\\])[^\\s\"\\\\{}\\[\\],]{4,}"))
    );

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@([A-Za-z0-9-]+\\.)+[A-Za-z]{2,}");
    private static final Pattern CARD = Pattern.compile("(?<!\\d)(\\d[ -]?){12,18}\\d(?!\\d)");

    private SensitivePatterns() {
    }

    /** @return the name of the first matching rule (never the matched text), or empty */
    public static Optional<String> firstMatch(String content) {
        if (content == null) {
            return Optional.empty();
        }
        for (Rule rule : RULES) {
            if (rule.pattern().matcher(content).find()) {
                return Optional.of(rule.name());
            }
        }
        if (hasPersonalEmail(content)) {
            return Optional.of("email-address");
        }
        if (hasCardNumber(content)) {
            return Optional.of("payment-card-number");
        }
        return Optional.empty();
    }

    // Reserved documentation / test domains (RFC 2606 / 6761) are not someone's address.
    private static boolean hasPersonalEmail(String content) {
        Matcher matcher = EMAIL.matcher(content);
        while (matcher.find()) {
            String domain = matcher.group().substring(matcher.group().indexOf('@') + 1).toLowerCase(Locale.ROOT);
            boolean reserved = domain.matches("(.+\\.)?example\\.(com|org|net)") || domain.endsWith(".example") || domain.endsWith(".test")
                    || domain.endsWith(".invalid") || domain.endsWith(".localhost");
            if (!reserved) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCardNumber(String content) {
        Matcher matcher = CARD.matcher(content);
        while (matcher.find()) {
            String digits = matcher.group().replaceAll("[ -]", "");
            if (digits.length() >= 13 && digits.length() <= 19 && luhn(digits)) {
                return true;
            }
        }
        return false;
    }

    private static boolean luhn(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int digit = digits.charAt(i) - '0';
            if (twice) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
            twice = !twice;
        }
        return sum % 10 == 0;
    }
}
