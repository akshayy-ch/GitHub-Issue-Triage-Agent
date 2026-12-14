package com.akshay.triageagent.webhook;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class SignedFixture {
    static final String ISSUE = """
            {"action":"opened","repository":{"full_name":"TEST-FIXTURES/triage-fixture"},
             "issue":{"number":42,"updated_at":"2026-01-02T03:04:05.123456789Z",
             "title":"synthetic-title-marker","body":"fixture","state":"open","user":{"login":"author"},
             "author_association":"NONE","labels":[{"name":"test"}]},
             "sender":{"login":"User","type":"User"},"future":{"field":true}}
            """;

    static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static String signature(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(bytes(secret), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }
}
