package com.rapportai.core.refund;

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
 * POST /api/v1/me/refunds carries out an approved refund. The customer comes from the session; the
 * approval must be this customer's and this ticket's, APPROVED, unexpired, and match the body exactly.
 */
@RestController
@RequestMapping("/api/v1/me")
public class RefundController {

	private static final String REPLAYED_HEADER = "Idempotent-Replayed";

	private final RefundWriteService refunds;

	public RefundController(RefundWriteService refunds) {
		this.refunds = refunds;
	}

	@PostMapping("/refunds")
	ResponseEntity<String> refund(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId,
			@Valid @RequestBody RefundRequest request) {
		var result = refunds.refund(customerId, request);
		var response = ResponseEntity.status(result.status()).contentType(MediaType.APPLICATION_JSON);
		if (result.replayed()) {
			response.header(REPLAYED_HEADER, "true");
		}
		return response.body(result.body()); // the stored JSON, byte for byte
	}
}
