package com.akshay.triageagent.queue;

import java.util.concurrent.ThreadLocalRandom;

public final class RetryPolicy {
    private RetryPolicy() {}

    public static int delayMillis(int attempt) {
        int base = switch (attempt) {
            case 1 -> 10000;
            case 2 -> 30000;
            default -> 90000;
        };
        return base + ThreadLocalRandom.current().nextInt(base / 5 + 1);
    }

    public static int fallbackMinutes(String previous) {
        return switch (previous) {
            case "RATE_LIMITED_1" -> 2;
            case "RATE_LIMITED_2" -> 4;
            case "RATE_LIMITED_4" -> 8;
            case "RATE_LIMITED_8", "RATE_LIMITED_16" -> 16;
            case null, default -> 1;
        };
    }
}
