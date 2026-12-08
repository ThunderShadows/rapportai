package com.rapportai.core.idempotency;

/** The response to send, and whether it was replayed from an earlier identical request. */
public record IdempotentResult(int status, String body, boolean replayed) {
}
