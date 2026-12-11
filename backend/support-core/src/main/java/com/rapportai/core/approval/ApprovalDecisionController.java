package com.rapportai.core.approval;

import static com.rapportai.core.common.ApproverKeyFilter.APPROVER_ID_ATTRIBUTE;

import java.util.UUID;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

/**
 * A person approves or rejects: POST /api/v1/approvals/{id}/approve|reject. Not under /me: the
 * approver does not act as the customer. ApproverKeyFilter sets the approver id.
 */
@RestController
@RequestMapping("/api/v1/approvals")
public class ApprovalDecisionController {

	private final ApprovalWriteService approvals;

	public ApprovalDecisionController(ApprovalWriteService approvals) {
		this.approvals = approvals;
	}

	@PostMapping("/{approvalId}/approve")
	ApprovalResponse approve(@RequestAttribute(APPROVER_ID_ATTRIBUTE) String approverId,
			@PathVariable UUID approvalId, @Valid @RequestBody(required = false) DecisionRequest body) {
		return approvals.decide(approvalId, Decision.APPROVE, approverId, note(body));
	}

	@PostMapping("/{approvalId}/reject")
	ApprovalResponse reject(@RequestAttribute(APPROVER_ID_ATTRIBUTE) String approverId,
			@PathVariable UUID approvalId, @Valid @RequestBody(required = false) DecisionRequest body) {
		return approvals.decide(approvalId, Decision.REJECT, approverId, note(body));
	}

	private static String note(DecisionRequest body) {
		return body == null ? null : body.note();
	}
}
