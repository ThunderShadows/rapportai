package com.rapportai.core.handoff;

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

/** POST /api/v1/me/handoffs (escalate_to_human). Always allowed; the customer comes from the session. */
@RestController
@RequestMapping("/api/v1/me")
public class HandoffController {

	private static final String REPLAYED_HEADER = "Idempotent-Replayed";

	private final HandoffWriteService handoffs;

	public HandoffController(HandoffWriteService handoffs) {
		this.handoffs = handoffs;
	}

	@PostMapping("/handoffs")
	ResponseEntity<String> escalate(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId,
			@Valid @RequestBody HandoffRequest request) {
		var result = handoffs.escalate(customerId, request);
		var response = ResponseEntity.status(result.status()).contentType(MediaType.APPLICATION_JSON);
		if (result.replayed()) {
			response.header(REPLAYED_HEADER, "true");
		}
		return response.body(result.body()); // the stored JSON, byte for byte
	}
}
