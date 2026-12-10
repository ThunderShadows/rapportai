package com.rapportai.core.approval;

import com.rapportai.core.idempotency.IdempotencyKey;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Body of POST /api/v1/me/approvals. params is checked per action by ApprovalParams; reason and
 * policy are shown to the approver and are not part of the request hash.
 */
public record ApprovalRequest(@NotBlank @Size(max = IdempotencyKey.MAX_ID_LENGTH) String ticketId,
		@NotBlank String action, @NotBlank @Size(max = IdempotencyKey.MAX_ID_LENGTH) String targetId,
		@NotNull Object params, @NotBlank String reason, @NotBlank @Size(max = 128) String policy) {

	/** In characters (code points), like the handoff summary. */
	public static final int MAX_REASON_CHARS = 1000;

	@AssertTrue(message = "reason must be at most " + MAX_REASON_CHARS + " characters")
	public boolean isReasonWithinLimit() {
		return reason == null || reason.codePointCount(0, reason.length()) <= MAX_REASON_CHARS;
	}
}
