package com.rapportai.core.planchange;

import java.util.UUID;

import com.rapportai.core.idempotency.IdempotencyKey;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Body of POST /api/v1/me/plan-changes. With an approvalId, subscriptionId and planCode must be exactly
 * what was approved. Without one (missing or null), only a downgrade or same-price change is allowed.
 * planCode is bound as the raw JSON value (Object) so Jackson never turns 42 into "42"; the service
 * accepts only a non-blank string of at most 128 characters (422 otherwise).
 */
public record PlanChangeRequest(@NotBlank @Size(max = IdempotencyKey.MAX_ID_LENGTH) String ticketId,
		UUID approvalId, @NotNull UUID subscriptionId, @NotNull Object planCode) {
}
