package com.cebp.location.stream;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Test double for one stream client: records every message, can be told to fail like a dead connection. */
class RecordingSink implements LocationStreamHub.Sink {
    record Received(long id, String event, String json) {}

    private final List<Received> received = new ArrayList<>();
    private volatile boolean closed;
    volatile boolean failOnSend;

    @Override
    public synchronized void send(long id, String event, String json) throws IOException {
        if (failOnSend) throw new IOException("connection reset");
        received.add(new Received(id, event, json));
    }

    @Override
    public void close() {
        closed = true;
    }

    boolean closed() {
        return closed;
    }

    synchronized List<Received> named(String event) {
        return received.stream().filter(r -> r.event().equals(event)).toList();
    }

    synchronized boolean has(String event, String textInData) {
        return received.stream().anyMatch(r -> r.event().equals(event) && r.json().contains(textInData));
    }
}
