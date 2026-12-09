package com.rapportai.core.handoff;

import com.rapportai.core.idempotency.IdempotencyKey;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Body of POST /api/v1/me/handoffs. Text is validated but never trimmed or rewritten. */
public record HandoffRequest(@NotBlank @Size(max = IdempotencyKey.MAX_ID_LENGTH) String ticketId,
		@NotBlank String reason, @NotBlank String summary) {

	/** In characters (code points), the unit agent-service cuts by; not UTF-16 units. */
	public static final int MAX_SUMMARY_CHARS = 1000;

	@AssertTrue(message = "must be one of the agent's handoff reasons")
	public boolean isReasonKnown() {
		return reason == null || HandoffReasons.ALL.contains(reason); // null is reported by @NotBlank
	}

	@AssertTrue(message = "summary must be at most " + MAX_SUMMARY_CHARS + " characters")
	public boolean isSummaryWithinLimit() {
		return summary == null || summary.codePointCount(0, summary.length()) <= MAX_SUMMARY_CHARS;
	}
}
