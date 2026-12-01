package com.rapportai.core.me;

import static com.rapportai.core.common.SessionCustomerFilter.CUSTOMER_ID_ATTRIBUTE;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Read actions for the session customer. The customer comes only from the session filter. */
@RestController
@RequestMapping("/api/v1/me")
public class MeController {

	private final MeQueryService queries;

	public MeController(MeQueryService queries) {
		this.queries = queries;
	}

	@GetMapping("/customer")
	CustomerResponse customer(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId) {
		return queries.customer(customerId);
	}

	@GetMapping("/subscriptions")
	List<SubscriptionResponse> subscriptions(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId) {
		return queries.subscriptions(customerId);
	}

	@GetMapping("/subscriptions/{subscriptionId}")
	SubscriptionResponse subscription(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId,
			@PathVariable UUID subscriptionId) {
		return queries.subscription(customerId, subscriptionId);
	}

	@GetMapping("/orders")
	List<OrderResponse> orders(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId) {
		return queries.orders(customerId);
	}

	@GetMapping("/orders/{orderId}")
	OrderResponse order(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId, @PathVariable UUID orderId) {
		return queries.order(customerId, orderId);
	}
}
