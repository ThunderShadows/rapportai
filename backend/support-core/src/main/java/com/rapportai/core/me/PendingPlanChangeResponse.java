package com.rapportai.core.me;

import java.time.Instant;
import java.util.UUID;

/**
 * A plan change waiting for its effective time (status SCHEDULED): a downgrade or same-price change
 * the scheduled-change job applies at the period end. Applied or skipped changes are never shown.
 */
public record PendingPlanChangeResponse(UUID planChangeId, String toPlanCode, String toPlanName, String direction,
		Instant effectiveAt) {
}
