package com.rapportai.core.handoff;

import java.time.Instant;
import java.util.UUID;

/** Stored with the idempotency key and replayed as-is, so a replay returns the original createdAt. */
public record HandoffResponse(UUID handoffId, String ticketId, String reason, Instant createdAt) {
}
