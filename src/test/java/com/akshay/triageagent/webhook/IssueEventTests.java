package com.akshay.triageagent.webhook;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import static com.akshay.triageagent.webhook.SignedFixture.*;
import static org.assertj.core.api.Assertions.*;

class IssueEventTests {
    @Test
    void explicitSnakeCaseAndDecisionOnlyFields() {
        var event = IssueEvent.parse(bytes(ISSUE)).orElseThrow();
        assertThat(event.updatedAt()).isEqualTo(Instant.parse("2026-01-02T03:04:05.123456789Z"));
        assertThat(event.sender()).isEqualTo("user");
        assertThat(IssueEvent.parse(bytes("{\"action\":\"closed\"}"))).isEmpty();
        assertThat(IssueEvent.parse(bytes("""
                {"action":"reopened","repository":{"full_name":"A/b"},"issue":{"number":2147483647,
                "updated_at":"2026-01-02T04:04:05+01:00"},"sender":{"login":"Ci[bot]"}}
                """)).orElseThrow()).isEqualTo(new IssueEvent("reopened", "A/b", Integer.MAX_VALUE,
                Instant.parse("2026-01-02T03:04:05Z"), "ci[bot]"));
    }

    @Test
    void malformedFieldsCannotBeCoerced() {
        for (String number : List.of("\"42\"", "42.0", "1e1", "-1", "0", "null", "true", "2147483648", "[]")) {
            invalid(ISSUE.replace(":42", ":" + number));
        }
        for (String time : List.of("2026-02-30T00:00:00Z", "2026-01-01", "2026-01-01T00:00:00",
                "2026-01-01T24:00:00Z", "2026-01-01T00:00:00.0123456789Z")) {
            invalid(ISSUE.replace("2026-01-02T03:04:05.123456789Z", time));
        }
        for (String field : List.of("issue", "number", "updated_at", "sender", "login", "repository", "full_name", "action")) {
            invalid(ISSUE.replace("\"" + field + "\"", "\"missing\""));
        }
        for (String name : List.of("owner", "/repo", "owner/..", "A/b/c", "a".repeat(40) + "/r", "a/" + "b".repeat(101))) {
            invalid(ISSUE.replace("TEST-FIXTURES/triage-fixture", name));
        }
        for (String action : List.of("\"\"", "null", "false", "{}", "\"a b\"", "\"" + "a".repeat(65) + "\"")) {
            invalid(ISSUE.replace("\"opened\"", action));
        }
        for (String body : List.of("", "null", "[]", "{}", ISSUE + " null", ISSUE.replace(":42", ":42,\"number\":1"),
                ISSUE.replace("\"User\"", "null"), ISSUE.replace("\"User\"", "\" \""))) {
            invalid(body);
        }
        assertThatThrownBy(() -> IssueEvent.parse(new byte[]{(byte) 0xff})).isInstanceOf(IssueEvent.InvalidPayload.class);
    }

    private static void invalid(String body) {
        assertThatThrownBy(() -> IssueEvent.parse(bytes(body))).isInstanceOf(IssueEvent.InvalidPayload.class);
    }

    @Test
    void normalizedBotListRejectsInvalidAccounts() {
        assertThat(new WebhookProperties(List.of("CI[Bot]", "Ci[bot]", "USER")).botLogins())
                .containsExactly("ci[bot]", "user");
        assertThat(new WebhookProperties(null).botLogins()).isEmpty();
        for (String bad : List.of("", "a\nb", " ", "x/y", "-user", "a".repeat(40), "user[bad]")) {
            assertThatThrownBy(() -> new WebhookProperties(List.of(bad))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void independentPythonFramingVectorsAndFullInstantPrecision() {
        String repository = "Test-Fixtures/Triage-Fixture";
        Instant instant = Instant.parse("2026-01-02T03:04:05.123456789Z");
        String key = IngestionKeys.job(repository, 42, "opened", instant);
        assertThat(key).isEqualTo("1de1e00a4ee4b8f01d290be898be26ef3a6280db288bd107b5a51e1c675b1b59");
        assertThat(IngestionKeys.job(repository, 43, "opened", instant)).isNotEqualTo(key);
        assertThat(IngestionKeys.job(repository, 42, "reopened", instant)).isNotEqualTo(key);
        assertThat(IngestionKeys.job(repository, 42, "opened", instant.plusNanos(1))).isNotEqualTo(key);
        Instant second = Instant.parse("2026-01-02T03:04:05Z");
        assertThat(IngestionKeys.job("a".repeat(39) + "/" + "b".repeat(100), Integer.MAX_VALUE, "reopened", second))
                .isEqualTo("06d072e96b7120b6781a84e1cc91d6d587e10c2b7d7ee209fe413fe34518cfb9");
        assertThat(IngestionKeys.job("ab/c", 1, "opened", second)).isEqualTo("56c29ab61def9e33fa2059efa3abc013c67d551e86f456c676c01c86c154c0ab");
        assertThat(IngestionKeys.job("a/bc", 1, "opened", second)).isEqualTo("8d29e60a2e355b4e51e69eb368b042b8e7ab25dbd0d7981a84b5f5a4702a567d");
    }
}
