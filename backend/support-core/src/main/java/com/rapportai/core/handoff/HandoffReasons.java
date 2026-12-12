package com.rapportai.core.handoff;

import java.util.Set;

/**
 * Every reason the agent can hand a ticket off with. Kept in sync with the CHECK in
 * V10__handoff_approval_reasons.sql and with HandoffReason in agent-service; a new reason needs a migration.
 */
public final class HandoffReasons {

	public static final Set<String> ALL = Set.of("out_of_scope", "unknown_tool", "empty_answer", "step_limit",
			"llm_unavailable", "llm_error", "unsupported_claim", "unsupported_citation", "no_policy",
			"tool_invalid_input", "tool_unauthorized", "tool_forbidden", "tool_not_found", "tool_backend_error",
			"tool_conflict", "refund_out_of_window", "refund_exceeds_charge", "not_a_duplicate", "plan_not_allowed",
			"multiple_approvals", "approval_rejected", "approval_expired");

	private HandoffReasons() {
	}
}
