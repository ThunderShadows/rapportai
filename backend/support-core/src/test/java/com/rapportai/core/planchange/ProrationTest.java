package com.rapportai.core.planchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.rapportai.core.common.ConflictException;
import com.rapportai.core.plan.Plan.BillingInterval;

/** price difference × seconds left ÷ seconds in the period, integers only, rounded down. */
class ProrationTest {

	// The monthly period ending 2027-01-31 starts 2026-12-31: 31 days = 2,678,400 seconds.
	private static final Instant START = Instant.parse("2026-12-31T00:00:00Z");

	private static final Instant END = Instant.parse("2027-01-31T00:00:00Z");

	@Test
	void halfwayThroughTheMonthMatchesThePolicyExample() {
		// Pro 49 USD -> Team 99 USD halfway through: (99 - 49) / 2 = 25 USD.
		var halfway = Instant.parse("2027-01-15T12:00:00Z");

		assertThat(Proration.cents(5000, halfway, END, BillingInterval.MONTH)).isEqualTo(2500);
	}

	@Test
	void atTheStartOfThePeriodTheWholeDifferenceIsCharged() {
		assertThat(Proration.cents(5000, START, END, BillingInterval.MONTH)).isEqualTo(5000);
	}

	@Test
	void oneSecondLeftRoundsDownToZero() {
		// 5000 × 1 ÷ 2,678,400 is 0.0019: rounded down, never up to 1 cent.
		assertThat(Proration.cents(5000, END.minusSeconds(1), END, BillingInterval.MONTH)).isZero();
	}

	@Test
	void fractionalCentsAreRoundedDown() {
		// 5000 × 1,000,000 ÷ 2,678,400 = 1866.8...
		assertThat(Proration.cents(5000, END.minusSeconds(1_000_000), END, BillingInterval.MONTH)).isEqualTo(1866);
	}

	@Test
	void yearlyPeriodIsOneYearEndingAtThePeriodEnd() {
		// 2026-01-31 .. 2027-01-31 is 365 days; half of it left charges half the difference.
		var half = Instant.parse("2027-01-31T00:00:00Z").minusSeconds(365L * 86_400 / 2);

		assertThat(Proration.cents(10_000, half, END, BillingInterval.YEAR)).isEqualTo(5000);
	}

	@Test
	void largeAmountsDoNotOverflow() {
		assertThat(Proration.cents(Long.MAX_VALUE / 2, START, END, BillingInterval.MONTH))
			.isEqualTo(Long.MAX_VALUE / 2);
	}

	@Test
	void periodAlreadyEndedIsAConflict() {
		assertThatThrownBy(() -> Proration.cents(5000, END, END, BillingInterval.MONTH))
			.isInstanceOf(ConflictException.class);
	}

	@Test
	void nowBeforeThePeriodStartIsAConflict() {
		// current_period_end more than one interval away: the data is off, so fail closed.
		assertThatThrownBy(() -> Proration.cents(5000, START.minusSeconds(1), END, BillingInterval.MONTH))
			.isInstanceOf(ConflictException.class);
	}
}
