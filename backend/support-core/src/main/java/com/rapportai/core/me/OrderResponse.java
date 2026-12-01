package com.rapportai.core.me;

import java.time.Instant;
import java.util.UUID;

import com.rapportai.core.order.CustomerOrder;

/** get_orders response. subscriptionId is null for one-off charges. */
public record OrderResponse(UUID id, UUID subscriptionId, long amountCents, String currency, String status,
		Instant createdAt) {

	static OrderResponse from(CustomerOrder order) {
		var subscription = order.getSubscription();
		return new OrderResponse(order.getId(), subscription == null ? null : subscription.getId(),
				order.getAmountCents(), order.getCurrency(), order.getStatus().name(), order.getCreatedAt());
	}
}
