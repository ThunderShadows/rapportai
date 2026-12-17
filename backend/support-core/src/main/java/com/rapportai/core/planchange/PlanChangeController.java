package com.rapportai.core.planchange;

import static com.rapportai.core.common.SessionCustomerFilter.CUSTOMER_ID_ATTRIBUTE;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

/**
 * POST /api/v1/me/plan-changes carries out a plan change. The customer comes from the session. With an
 * approvalId, the approval must be this customer's and this ticket's, APPROVED, unexpired, and match the
 * body exactly. Without one, only a downgrade or same-price change is scheduled; an upgrade is 409.
 */
@RestController
@RequestMapping("/api/v1/me")
public class PlanChangeController {

	private static final String REPLAYED_HEADER = "Idempotent-Replayed";

	private final PlanChangeWriteService planChanges;

	public PlanChangeController(PlanChangeWriteService planChanges) {
		this.planChanges = planChanges;
	}

	@PostMapping("/plan-changes")
	ResponseEntity<String> change(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId,
			@Valid @RequestBody PlanChangeRequest request) {
		var result = planChanges.change(customerId, request);
		var response = ResponseEntity.status(result.status()).contentType(MediaType.APPLICATION_JSON);
		if (result.replayed()) {
			response.header(REPLAYED_HEADER, "true");
		}
		return response.body(result.body()); // the stored JSON, byte for byte
	}
}
