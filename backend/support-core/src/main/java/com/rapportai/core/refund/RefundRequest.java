package com.rapportai.core.refund;

import java.util.UUID;

import com.rapportai.core.idempotency.IdempotencyKey;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Body of POST /api/v1/me/refunds. orderId and amountCents must be exactly what the approval holds.
 * amountCents is bound as the raw JSON value (Object) so Jackson never coerces "100", 100.0 or 1e2
 * into a long; the service accepts only an integer that fits a long (422 otherwise).
 */
public record RefundRequest(@NotBlank @Size(max = IdempotencyKey.MAX_ID_LENGTH) String ticketId,
		@NotNull UUID approvalId, @NotNull UUID orderId, @NotNull Object amountCents) {
}
