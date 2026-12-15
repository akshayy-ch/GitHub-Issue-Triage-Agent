package com.akshay.triageagent.github;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

public final class SearchKeywords {
    private static final Set<String> OPERATORS = Set.of("AND", "OR", "NOT");

    public static String clean(String input) {
        if (input == null || input.length() > 8192) throw new IllegalArgumentException("Invalid keywords");
        StringBuilder result = new StringBuilder();
        String normalized = Normalizer.normalize(input, Normalizer.Form.NFKC);
        for (String token : normalized.split("(?U)[\\s\\p{C}]+")) {
            if (token.contains(":") || token.contains("%") || token.startsWith("-")) continue;
            for (String word : token.split("[^\\p{L}\\p{M}\\p{N}_]+")) {
                if (word.isEmpty() || OPERATORS.contains(word.toUpperCase(Locale.ROOT))) continue;
                int room = 200 - result.length() - (result.isEmpty() ? 0 : 1);
                if (room <= 0) return result.toString();
                String part = clip(word, room);
                if (part.isEmpty() || OPERATORS.contains(part.toUpperCase(Locale.ROOT))) return result.toString();
                if (!result.isEmpty()) result.append(' ');
                result.append(part);
                if (part.length() < word.length()) return result.toString();
            }
        }
        if (result.isEmpty()) throw new IllegalArgumentException("No searchable keywords");
        return result.toString();
    }

    public static String clip(String value, int length) {
        if (value == null || value.length() <= length) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(length - 1)) ? length - 1 : length);
    }
}
