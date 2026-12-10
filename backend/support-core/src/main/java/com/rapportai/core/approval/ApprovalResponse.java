package com.rapportai.core.approval;

import java.time.Instant;
import java.util.UUID;

/**
 * An approval as stored. POST returns (and replays) it as it was created; GET returns its current
 * state, so callers read the decision with GET.
 */
public record ApprovalResponse(UUID approvalId, String ticketId, String action, String targetId, Object params,
		String status, String reason, String policy, String decidedBy, Instant decidedAt, String decisionNote,
		Instant expiresAt, Instant createdAt) {
}
