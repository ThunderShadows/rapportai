package com.rapportai.core.approval;

import static com.rapportai.core.common.SessionCustomerFilter.CUSTOMER_ID_ATTRIBUTE;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

/**
 * POST /api/v1/me/approvals asks a person to approve a refund or plan change; GET reads its current
 * state. The customer comes from the session. Deciding is a separate, later endpoint.
 */
@RestController
@RequestMapping("/api/v1/me")
public class ApprovalController {

	private static final String REPLAYED_HEADER = "Idempotent-Replayed";

	private final ApprovalWriteService approvals;

	public ApprovalController(ApprovalWriteService approvals) {
		this.approvals = approvals;
	}

	@PostMapping("/approvals")
	ResponseEntity<String> request(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId,
			@Valid @RequestBody ApprovalRequest request) {
		var result = approvals.request(customerId, request);
		var response = ResponseEntity.status(result.status()).contentType(MediaType.APPLICATION_JSON);
		if (result.replayed()) {
			response.header(REPLAYED_HEADER, "true");
		}
		return response.body(result.body()); // the stored JSON, byte for byte
	}

	@GetMapping("/approvals/{approvalId}")
	ApprovalResponse get(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId, @PathVariable UUID approvalId) {
		return approvals.get(customerId, approvalId);
	}
}
