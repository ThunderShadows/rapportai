package com.rapportai.core.planchange;

import java.time.Instant;
import java.util.UUID;

/** A carried-out plan change, as stored for replay. orderId is null when nothing was charged. */
public record PlanChangeResponse(UUID planChangeId, String ticketId, UUID approvalId, UUID subscriptionId,
		String fromPlanCode, String toPlanCode, String toPlanName, String direction, String status,
		Instant effectiveAt, long prorationCents, UUID orderId, Instant createdAt) {
}
