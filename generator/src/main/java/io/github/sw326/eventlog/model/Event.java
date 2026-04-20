package io.github.sw326.eventlog.model;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record Event(
    UUID eventUuid,
    EventType type,
    Long userId,
    long siteId,
    Long classId,
    Instant occurredAt,
    Instant receivedAt,
    Map<String, Object> payload
) {
    public Event {
       if (eventUuid == null) throw new IllegalArgumentException("eventUuid is required"); 
       if (type == null) throw new IllegalArgumentException("type is required"); 
       if (occurredAt == null) throw new IllegalArgumentException("occurredAt is required");
       if (receivedAt == null) throw new IllegalArgumentException("receivedAt is required");
       if (payload == null) throw new IllegalArgumentException("payload is required"); 
    }
}