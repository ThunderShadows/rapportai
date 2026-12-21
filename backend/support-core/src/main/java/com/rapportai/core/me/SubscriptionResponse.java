package com.rapportai.core.me;

import java.time.Instant;
import java.util.UUID;

import com.rapportai.core.subscription.Subscription;

/**
 * get_subscription response, with the plan flattened in so the agent sees the price. pendingPlanChange
 * is the subscription's SCHEDULED plan change, or null when there is none.
 */
public record SubscriptionResponse(UUID id, String planCode, String planName, long priceCents, String currency,
		String billingInterval, String status, Instant currentPeriodEnd, PendingPlanChangeResponse pendingPlanChange) {

	static SubscriptionResponse from(Subscription subscription, PendingPlanChangeResponse pending) {
		var plan = subscription.getPlan();
		return new SubscriptionResponse(subscription.getId(), plan.getCode(), plan.getName(), plan.getPriceCents(),
				plan.getCurrency(), plan.getBillingInterval().name(), subscription.getStatus().name(),
				subscription.getCurrentPeriodEnd(), pending);
	}
}
