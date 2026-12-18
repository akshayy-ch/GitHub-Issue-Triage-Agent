package com.akshay.triageagent.approval;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("api")
final class Confirmations {
    record Selection(List<String> labels, String comment) {
        Selection { labels = labels.stream().sorted().toList(); }
    }
    record Binding(UUID proposal, int revision, long reviewer, String repository, int number,
                   long issueId, String snapshot, Selection selection) {}
    private record Ticket(Binding binding, long created) {}

    private final LinkedHashMap<UUID, Ticket> tickets = new LinkedHashMap<>();
    private final LongSupplier clock;

    Confirmations() { this(System::nanoTime); }
    Confirmations(LongSupplier clock) { this.clock = clock; }

    synchronized UUID issue(Binding binding) {
        if (tickets.size() >= 1024) tickets.pollFirstEntry();
        var id = UUID.randomUUID();
        tickets.put(id, new Ticket(binding, clock.getAsLong()));
        return id;
    }

    synchronized boolean consume(UUID id, Binding binding) {
        var ticket = tickets.remove(id);
        return ticket != null && clock.getAsLong() - ticket.created < Duration.ofMinutes(5).toNanos()
                && ticket.binding.equals(binding);
    }
}
