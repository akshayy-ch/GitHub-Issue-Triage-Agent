package com.akshay.triageagent.webhook;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static com.akshay.triageagent.webhook.SignedFixture.*;
import static org.assertj.core.api.Assertions.*;

class HmacSignatureFilterTests {
    private static final String SIGNATURE = "X-Hub-Signature-256";
    private static final String DELIVERY = "X-GitHub-Delivery";
    private static final String EVENT = "X-GitHub-Event";
    private static final String KEY = "fixture-key";
    private static final String VECTOR = "sha256=cfd586a7d66816ba6fb7aa15698f2dc5365421a34e7f43c2a869f60235a0546d";
    private final HmacSignatureFilter filter = new HmacSignatureFilter(KEY);

    private static MockHttpServletRequest request(byte[] body) {
        var request = new MockHttpServletRequest("POST", "/webhooks/github");
        request.setContent(body);
        request.addHeader(DELIVERY, "fixture-1");
        request.addHeader(EVENT, "issues");
        return request;
    }

    private void rejected(MockHttpServletRequest request, int expected) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Request reached controller"));
        assertThat(response.getStatus()).isEqualTo(expected);
        assertThat(response.getContentAsString()).doesNotContain(KEY, VECTOR, "fixture-body");
    }

    @Test
    void knownVectorAndScopedMdcSurviveDownstreamFailure() throws Exception {
        MDC.put("other", "keep");
        MDC.put("deliveryId", "outer");
        try {
            var request = request(bytes("fixture-body"));
            request.addHeader(SIGNATURE, VECTOR);
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                assertThat(MDC.get("deliveryId")).isEqualTo("fixture-1");
                assertThat(MDC.get("other")).isEqualTo("keep");
                assertThat(req.getInputStream().readAllBytes()).isEqualTo(bytes("fixture-body"));
            });
            assertThat(MDC.get("deliveryId")).isEqualTo("outer");
            MDC.remove("deliveryId");
            var failing = request(bytes("fixture-body"));
            failing.addHeader(SIGNATURE, VECTOR);
            assertThatThrownBy(() -> filter.doFilter(failing, new MockHttpServletResponse(), (req, res) -> {
                assertThat(MDC.get("deliveryId")).isEqualTo("fixture-1");
                throw new IOException("fixture");
            })).isInstanceOf(IOException.class);
            assertThat(MDC.get("deliveryId")).isNull();
            assertThat(MDC.get("other")).isEqualTo("keep");
            assertThat(request.getAttribute(HmacSignatureFilter.BODY)).isNull();
            assertThat(failing.getAttribute(HmacSignatureFilter.BODY)).isNull();
        } finally {
            MDC.remove("deliveryId");
            MDC.remove("other");
        }
    }

    @Test
    void replaysExactUtf8BytesAndSupportsSynchronousReads() throws Exception {
        byte[] body = bytes("\u00fc\n");
        var request = request(body);
        request.addHeader(SIGNATURE, "sha256=a0596c1f376dabf767cd08fd6e046f68aeab456ff93f8c8f6ccbff5625e090c9");
        var response = new MockHttpServletResponse();
        new HmacSignatureFilter("fixtur\u00e9-key").doFilter(request, response, (req, res) -> {
            assertThat(req).isInstanceOf(CachedBodyRequest.class);
            assertThat(req.isAsyncSupported()).isFalse();
            var input = req.getInputStream();
            assertThat(input.isReady()).isTrue();
            assertThat(input.isFinished()).isFalse();
            assertThat(input.readAllBytes()).isEqualTo(body);
            assertThat(input.isFinished()).isTrue();
            assertThat(input.read()).isEqualTo(-1);
            assertThatThrownBy(() -> input.setReadListener(null)).isInstanceOf(IllegalStateException.class);
            assertThat(req.getReader().readLine()).isEqualTo("\u00fc");
            assertThat(req.getInputStream().readAllBytes()).isEqualTo(body);
        });
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void signatureIsUniqueStrictAndCoversEveryByte() throws Exception {
        rejected(request(bytes("fixture-body")), 401);
        for (String invalid : List.of("", "sha1=123", VECTOR.substring(1), VECTOR + "0", VECTOR + " ",
                VECTOR.substring(0, 70), "sha256=" + "g".repeat(64), "sha256=" + "0".repeat(64))) {
            var request = request(bytes("fixture-body"));
            request.addHeader(SIGNATURE, invalid);
            rejected(request, 401);
        }
        var duplicate = request(bytes("fixture-body"));
        duplicate.addHeader(SIGNATURE, VECTOR);
        duplicate.addHeader(SIGNATURE, VECTOR);
        rejected(duplicate, 401);
        var changed = request(bytes("fixture-bodz"));
        changed.addHeader(SIGNATURE, VECTOR);
        rejected(changed, 401);
    }

    @Test
    void enforcesBothDeclaredAndStreamLimits() throws Exception {
        int limit = 1_048_576;
        for (int declared : new int[]{-1, 10, limit, limit + 1}) {
            for (int actual : new int[]{limit, limit + 1}) {
                byte[] bytes = new byte[actual];
                Arrays.fill(bytes, (byte) 'a');
                var request = new MockHttpServletRequest("POST", "/webhooks/github") {
                    @Override public long getContentLengthLong() { return declared; }
                };
                request.setContent(bytes);
                request.addHeader(SIGNATURE, signature(KEY, bytes));
                request.addHeader(EVENT, "ping");
                request.addHeader(DELIVERY, "a".repeat(64));
                var response = new MockHttpServletResponse();
                filter.doFilter(request, response, (req, res) -> ((jakarta.servlet.http.HttpServletResponse) res).setStatus(204));
                assertThat(response.getStatus()).isEqualTo(actual > limit || declared > limit ? 413 : 204);
            }
        }
    }

    @Test
    void requiresUniqueSafeMetadataAndRejectsCompression() throws Exception {
        for (String name : List.of(DELIVERY, EVENT)) {
            var missing = request(bytes("fixture-body"));
            missing.addHeader(SIGNATURE, VECTOR);
            missing.removeHeader(name);
            rejected(missing, 400);
            for (String value : List.of("", "x".repeat(65), "bad\nline", "a,b", "bad id", "two")) {
                var req = request(bytes("fixture-body"));
                req.addHeader(SIGNATURE, VECTOR);
                if (!value.equals("two")) {
                    req.removeHeader(name);
                }
                req.addHeader(name, value);
                rejected(req, 400);
            }
        }
        var compressed = request(bytes("fixture-body"));
        compressed.addHeader(SIGNATURE, VECTOR);
        compressed.addHeader("Content-Encoding", "gzip");
        rejected(compressed, 415);
    }
}
