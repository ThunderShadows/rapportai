package com.rapportai.core.idempotency;

import java.util.UUID;

/**
 * ticket_id + action + target_id, scoped to the session customer. Built by support-core from the
 * validated request, never sent by the client (I3). The SQL CHECKs repeat these limits.
 */
public record IdempotencyKey(UUID customerId, String ticketId, WriteAction action, String targetId) {

	public static final int MAX_ID_LENGTH = 128;

	public IdempotencyKey {
		if (customerId == null || action == null) {
			throw new IllegalArgumentException("customerId and action are required");
		}
		requireId("ticketId", ticketId);
		requireId("targetId", targetId);
	}

	private static void requireId(String name, String value) {
		if (value == null || value.isBlank() || value.length() > MAX_ID_LENGTH) {
			throw new IllegalArgumentException(name + " must be non-blank and at most " + MAX_ID_LENGTH + " characters");
		}
	}
}
