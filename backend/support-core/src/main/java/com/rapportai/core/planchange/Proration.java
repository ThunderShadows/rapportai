package com.rapportai.core.planchange;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import com.rapportai.core.common.ConflictException;
import com.rapportai.core.plan.Plan.BillingInterval;

/**
 * Upgrade charge for the rest of the current period: price difference × seconds left ÷ seconds in the
 * period, integers only, rounded down (in the customer's favour). The period is the one MONTH or YEAR
 * interval (UTC calendar) ending at current_period_end.
 */
final class Proration {

	private Proration() {
	}

	static long cents(long priceDifferenceCents, Instant now, Instant periodEnd, BillingInterval interval) {
		var end = periodEnd.atZone(ZoneOffset.UTC);
		var start = (interval == BillingInterval.YEAR ? end.minusYears(1) : end.minusMonths(1)).toInstant();
		long inPeriod = Duration.between(start, periodEnd).getSeconds();
		long left = Duration.between(now, periodEnd).getSeconds();
		if (left <= 0 || left > inPeriod) {
			// Period over, or current_period_end further away than one interval: fail closed.
			throw new ConflictException("The subscription is not inside its current billing period.");
		}
		// BigInteger so a large price times a year of seconds cannot overflow; divide() rounds down.
		return BigInteger.valueOf(priceDifferenceCents)
			.multiply(BigInteger.valueOf(left))
			.divide(BigInteger.valueOf(inPeriod))
			.longValueExact();
	}
}
