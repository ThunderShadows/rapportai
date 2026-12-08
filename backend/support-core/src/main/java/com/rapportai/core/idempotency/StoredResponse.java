package com.rapportai.core.idempotency;

/** What a write returns: HTTP status and JSON body. Stored on the key row and replayed as-is. */
public record StoredResponse(int status, String body) {
}
