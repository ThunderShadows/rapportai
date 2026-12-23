package com.rapportai.core.billing;

import java.util.UUID;

/**
 * Takes a payment. There is no real payment provider yet: {@link SimulatedPaymentGateway} accepts
 * every charge. The renewal id is the charge's idempotency key, so a real provider can be asked to
 * charge a renewal at most once even if the call is repeated.
 */
public interface PaymentGateway {

	enum Charge {

		PAID, DECLINED

	}

	/** Charge {@code amountCents} (more than 0) in {@code currency}. A thrown exception means unknown. */
	Charge charge(UUID renewalId, UUID customerId, long amountCents, String currency);

}
