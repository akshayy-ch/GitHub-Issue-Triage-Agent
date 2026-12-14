package com.akshay.triageagent.webhook;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

final class IngestionKeys {
    private IngestionKeys() {}

    static String job(String configuredRepository, int number, String action, Instant updatedAt) {
        var hash = sha256();
        hash.update("triage-job:v1".getBytes(StandardCharsets.US_ASCII));
        for (String field : new String[]{configuredRepository, Integer.toString(number), action, updatedAt.toString()}) {
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            hash.update(bytes);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    static long replayLock(byte[] payloadDigest) {
        var hash = sha256();
        hash.update("triage-replay:v1".getBytes(StandardCharsets.US_ASCII));
        return ByteBuffer.wrap(hash.digest(payloadDigest)).getLong();
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
}
