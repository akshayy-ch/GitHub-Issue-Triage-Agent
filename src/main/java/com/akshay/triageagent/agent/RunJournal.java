package com.akshay.triageagent.agent;

import java.math.BigDecimal;

public interface RunJournal {
    record Reservation(int turn, int input, int output, BigDecimal cost) {}
    record Usage(Integer prompt, Integer candidates, Integer total, Integer cached, Integer thoughts, Integer tool) {}
    record Observation(String disposition, Usage usage, String version, Integer status, long millis, BigDecimal cost, boolean invalid) {}
    record Tool(int step, String name, String arguments, String result, long millis, boolean success, String error) {}

    void reserve(Reservation reservation);
    void reconcile(Reservation reservation, Observation observation);
    void tool(Tool invocation);
}
