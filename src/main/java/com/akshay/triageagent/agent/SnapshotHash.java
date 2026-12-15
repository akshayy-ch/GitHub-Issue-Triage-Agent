package com.akshay.triageagent.agent;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.akshay.triageagent.github.GithubResponses.*;

public final class SnapshotHash {
    private SnapshotHash() {}

    public static String review(Issue issue) {
        var labels = issue.labels().stream().map(Label::name).sorted().toList();
        return digest("triage.review.v1", issue.title(), issue.body(), issue.state(), Json.encode(labels));
    }

    public static String content(Issue issue) {
        return digest("triage.content.v1", issue.title(), issue.body(), issue.state());
    }

    static String digest(String... fields) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                byte[] bytes = field == null ? null : field.getBytes(StandardCharsets.UTF_8);
                sha.update(ByteBuffer.allocate(4).putInt(bytes == null ? -1 : bytes.length).array());
                if (bytes != null) sha.update(bytes);
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
