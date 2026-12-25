package com.akshay.triageagent.webhook;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

public final class HmacSignatureFilter extends OncePerRequestFilter {
    static final String PATH = "/webhooks/github";
    public static final RequestMatcher ENDPOINT = request -> "POST".equals(request.getMethod())
            && request.getRequestURI().equals(request.getContextPath() + PATH);
    static final int LIMIT = 1_048_576;
    static final String BODY = "triage.verifiedWebhook";
    private static final Pattern SIGNATURE = Pattern.compile("sha256=[0-9a-fA-F]{64}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Logger LOG = LoggerFactory.getLogger(HmacSignatureFilter.class);
    private final SecretKeySpec key;

    public HmacSignatureFilter(String secret) {
        key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !ENDPOINT.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String signature = single(request, "X-Hub-Signature-256");
        if (!SIGNATURE.matcher(signature).matches()) {
            reject(response, 401, "invalid_signature");
            return;
        }
        if (request.getContentLengthLong() > LIMIT) {
            reject(response, 413, "body_too_large");
            return;
        }
        if (request.getHeader("Content-Encoding") != null
                && !"identity".equalsIgnoreCase(single(request, "Content-Encoding"))) {
            reject(response, 415, "unsupported_encoding");
            return;
        }
        byte[] body = request.getInputStream().readNBytes(LIMIT + 1);
        if (body.length > LIMIT) {
            reject(response, 413, "body_too_large");
            return;
        }
        String delivery = single(request, "X-GitHub-Delivery");
        if (!MessageDigest.isEqual(sign(body), HexFormat.of().parseHex(signature, 7, signature.length()))) {
            LOG.warn("Webhook signature rejected");
            reject(response, 401, "invalid_signature");
            return;
        }
        if (!TOKEN.matcher(delivery).matches() || !TOKEN.matcher(single(request, "X-GitHub-Event")).matches()) {
            reject(response, 400, "invalid_headers");
            return;
        }
        var previous = MDC.getCopyOfContextMap();
        for (String k : java.util.List.of("jobId","issueNumber","attempt","executionId","proposalId","runId","generation")) MDC.remove(k);
        try {
            MDC.put("deliveryId", delivery);
            request.setAttribute(BODY, body);
            chain.doFilter(new CachedBodyRequest(request, body), response);
        } finally {
            request.removeAttribute(BODY);
            if (previous == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        }
    }

    private byte[] sign(byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(body);
        } catch (GeneralSecurityException ignored) {
            throw new IllegalStateException("Webhook authentication unavailable");
        }
    }

    private static String single(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) {
            return "";
        }
        String value = values.nextElement();
        return values.hasMoreElements() ? "" : value;
    }

    private static void reject(HttpServletResponse response, int status, String reason) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"status\":\"" + reason + "\"}");
    }
}
