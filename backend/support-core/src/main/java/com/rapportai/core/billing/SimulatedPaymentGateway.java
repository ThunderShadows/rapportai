package com.rapportai.core.billing;

import java.util.UUID;

import org.springframework.stereotype.Component;

/** Accepts every charge, as upgrades already assume: support-core has no payment provider yet. */
@Component
public class SimulatedPaymentGateway implements PaymentGateway {

	@Override
	public Charge charge(UUID renewalId, UUID customerId, long amountCents, String currency) {
		return Charge.PAID;
	}

}
