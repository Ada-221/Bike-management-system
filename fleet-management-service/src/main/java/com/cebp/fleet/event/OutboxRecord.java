package com.cebp.fleet.event;

/** An event that can be staged in fleet_outbox: it has an event ID and a unique position in the outbox order. */
public interface OutboxRecord {

    String eventId();

    long stateRevision();
}
