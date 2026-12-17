package com.akshay.triageagent.snapshot;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

public final class RepositoryPaths {
    private static final Set<String> BLOCKED = Set.of(".git", ".ssh", ".aws", ".gnupg", ".azure",
            ".kube", ".docker", ".config", ".gradle", ".m2", ".idea", "node_modules", "vendor",
            "target", "dist", "build", "out", "bin", "coverage", "__pycache__", ".npmrc", ".netrc",
            ".pypirc", "id_ed25519", "id_dsa", "id_ecdsa", ".git-credentials");

    private RepositoryPaths() {}

    public static boolean valid(String name) {
        if (name.isEmpty() || bytes(name)>240 || !Normalizer.isNormalized(name, Normalizer.Form.NFKC)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(name)) return false;
        String[] parts = name.split("/", -1);
        if (parts.length > 32) return false;
        for (String part : parts) {
            if (part.isBlank() || bytes(part)>120 || part.endsWith(".") || part.endsWith(" ")
                    || part.matches("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9]|conin\\$|conout\\$) *(\\..*)?")
                    || part.matches("(?s).*[\\p{Cc}\\p{Cf}\\\\:*?\"<>|\\uFFFD].*")) return false;
        }
        return true;
    }

    static boolean searchable(String name) {
        for (String p : name.toLowerCase(Locale.ROOT).split("/")) {
            if (BLOCKED.contains(p) || p.startsWith(".env") || p.startsWith("id_rsa") || p.startsWith("id_ed25519") || p.startsWith("id_ecdsa")
                    || p.startsWith("id_dsa") || p.contains("password") || p.contains("private_key")
                    || p.contains("secret") || p.contains("credential") || p.contains("keystore")
                    || p.matches(".*\\.(pem|key|p12|pfx|jks|der|class|jar|zip|exe|dll|so|png|jpg|gif|pdf)")) return false;
        }
        return true;
    }

    private static int bytes(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }
}
