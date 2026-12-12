package com.rapportai.core.refund;

import java.time.Instant;
import java.util.UUID;

/** A carried-out refund, as stored for replay. */
public record RefundResponse(UUID refundId, String ticketId, UUID approvalId, UUID orderId, long amountCents,
		String status, Instant createdAt) {
}
