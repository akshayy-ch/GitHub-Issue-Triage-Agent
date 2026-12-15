package com.akshay.triageagent.queue;

final class SnapshotFailure extends RetryableException {
    private final String category;
    SnapshotFailure(String category) { this.category = category; }
    String category() { return category; }
}
