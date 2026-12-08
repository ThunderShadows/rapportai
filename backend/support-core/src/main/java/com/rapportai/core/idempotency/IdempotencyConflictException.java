package com.rapportai.core.idempotency;

/** Same idempotency key, different request: no side effect. Becomes 409 once a write endpoint uses it. */
public class IdempotencyConflictException extends RuntimeException {

	public IdempotencyConflictException(String message) {
		super(message);
	}
}
