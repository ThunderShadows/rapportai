package com.rapportai.core.note;

import java.time.Instant;
import java.util.UUID;

/** Stored with the idempotency key and replayed as-is, so a replay returns the original createdAt. */
public record NoteResponse(UUID noteId, String ticketId, Instant createdAt) {
}
