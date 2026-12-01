package com.rapportai.core.me;

import java.time.Instant;
import java.util.UUID;

import com.rapportai.core.customer.Customer;

/** get_customer response. A record, so the entity never leaks into the API. */
public record CustomerResponse(UUID id, String email, String name, Instant createdAt) {

	static CustomerResponse from(Customer customer) {
		return new CustomerResponse(customer.getId(), customer.getEmail(), customer.getName(), customer.getCreatedAt());
	}
}
