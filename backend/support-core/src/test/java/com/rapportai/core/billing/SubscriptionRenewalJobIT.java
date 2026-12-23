package com.rapportai.core.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.rapportai.core.billing.SubscriptionRenewalJob.Run;
import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.plan.Plan;
import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.plan.PlanRepository;
import com.rapportai.core.planchange.ScheduledPlanChangeJob;
import com.rapportai.core.subscription.Subscription;
import com.rapportai.core.subscription.SubscriptionRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;
import com.rapportai.core.testsupport.SettableClock;

/**
 * The job that renews ACTIVE subscriptions at their period end. Tests call runOnce() by hand. The
 * database is shared with other test classes, so all times here are in 2020 (nothing else is due
 * then), every assertion is about this test's own rows, and runs are drained until nothing renews.
 */
@SpringBootTest
class SubscriptionRenewalJobIT extends PostgresContainerSupport {

	@TestConfiguration
	static class TestBeans {

		@Bean
		@Primary
		SettableClock settableClock() {
			return new SettableClock();
		}

		@Bean
		@Primary
		ScriptedPaymentGateway scriptedPaymentGateway() {
			return new ScriptedPaymentGateway();
		}
	}

	/** Pays unless told to decline a customer; counts calls; can make two charges meet. */
	static class ScriptedPaymentGateway implements PaymentGateway {

		final Set<UUID> declining = ConcurrentHashMap.newKeySet();

		private final Map<UUID, AtomicInteger> calls = new ConcurrentHashMap<>();

		private volatile UUID meetFor;

		private volatile CountDownLatch meet;

		@Override
		public Charge charge(UUID renewalId, UUID customerId, long amountCents, String currency) {
			calls.computeIfAbsent(customerId, id -> new AtomicInteger()).incrementAndGet();
			if (customerId.equals(meetFor)) { // wait briefly for a second charge of the same customer
				meet.countDown();
				try {
					meet.await(1, TimeUnit.SECONDS);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			return declining.contains(customerId) ? Charge.DECLINED : Charge.PAID;
		}

		int calls(UUID customerId) {
			var count = calls.get(customerId);
			return count == null ? 0 : count.get();
		}

		void meetTwiceFor(UUID customerId) {
			meet = new CountDownLatch(2);
			meetFor = customerId;
		}

		void reset() {
			declining.clear();
			calls.clear();
			meetFor = null;
		}
	}

	private record RenewalRow(UUID planId, Instant periodEnd, Instant newPeriodEnd, long amountCents,
			String currency, String status, UUID orderId) {
	}

	private record OrderRow(UUID id, long amountCents, String currency, String status) {
	}

	private static final Instant PERIOD_END = Instant.parse("2020-01-31T00:00:00Z");

	private static final Instant NEXT_END = Instant.parse("2020-02-29T00:00:00Z"); // 2020 is a leap year

	@Autowired
	CustomerRepository customers;

	@Autowired
	PlanRepository plans;

	@Autowired
	SubscriptionRepository subscriptions;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	SettableClock clock;

	@Autowired
	ScriptedPaymentGateway gateway;

	@Autowired
	SubscriptionRenewalJob job;

	@Autowired
	ScheduledPlanChangeJob planChangeJob;

	private String run;

	private Customer customer;

	private Plan pro; // 4900 USD monthly

	private Plan basic; // 900 USD monthly

	@BeforeEach
	void seed() {
		gateway.reset();
		run = UUID.randomUUID().toString();
		customer = customers.save(new Customer("renew-" + run + "@example.com", "Renewal Customer"));
		pro = plan("pro", 4900, BillingInterval.MONTH);
		basic = plan("basic", 900, BillingInterval.MONTH);
	}

	// 1
	@Test
	void aDueSubscriptionIsChargedTheFullPriceAndItsPeriodMovesOneMonth() {
		var sub = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END);
		clock.set(PERIOD_END); // due exactly at the period end

		var result = drain();

		assertThat(result.renewed()).containsExactly(sub.getId());
		var orders = orders(sub);
		assertThat(orders).hasSize(1);
		assertThat(orders.get(0)).extracting(OrderRow::amountCents, OrderRow::currency, OrderRow::status)
			.containsExactly(4900L, "USD", "PAID");
		assertThat(renewals(sub)).containsExactly(
				new RenewalRow(pro.getId(), PERIOD_END, NEXT_END, 4900, "USD", "PAID", orders.get(0).id()));
		assertThat(periodEnd(sub)).isEqualTo(NEXT_END);
		assertThat(status(sub)).isEqualTo("ACTIVE");
		assertThat(gateway.calls(customer.getId())).isEqualTo(1);

		drain(); // nothing more is due

		assertThat(orders(sub)).hasSize(1);
		assertThat(renewals(sub)).hasSize(1);
		assertThat(gateway.calls(customer.getId())).isEqualTo(1);
	}

	// 2
	@Test
	void aSubscriptionNotYetDueIsLeftAlone() {
		var sub = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END);
		clock.set(PERIOD_END.minusSeconds(1));

		var result = drain();

		assertThat(result.renewed()).doesNotContain(sub.getId());
		assertThat(renewals(sub)).isEmpty();
		assertThat(orders(sub)).isEmpty();
		assertThat(periodEnd(sub)).isEqualTo(PERIOD_END);
	}

	// 3
	@Test
	void aScheduledDowngradeAppliedFirstIsChargedAtTheNewPrice() {
		var sub = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END);
		scheduleChange(sub, pro, basic, PERIOD_END);
		clock.set(PERIOD_END);

		drainPlanChanges();
		drain();

		assertThat(renewals(sub)).extracting(RenewalRow::planId, RenewalRow::amountCents)
			.containsExactly(tuple(basic.getId(), 900L));
		assertThat(orders(sub)).extracting(OrderRow::amountCents).containsExactly(900L);
		assertThat(periodEnd(sub)).isEqualTo(NEXT_END);
	}

	// 4
	@Test
	void aSubscriptionWithADueChangeNotYetAppliedIsNotRenewed() {
		var sub = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END);
		scheduleChange(sub, pro, basic, PERIOD_END);
		clock.set(PERIOD_END);

		var result = drain(); // the plan change job has not run

		assertThat(result.renewed()).doesNotContain(sub.getId());
		assertThat(result.failed()).doesNotContain(sub.getId());
		assertThat(renewals(sub)).isEmpty();
		assertThat(orders(sub)).isEmpty();
		assertThat(periodEnd(sub)).isEqualTo(PERIOD_END);
		assertThat(gateway.calls(customer.getId())).isZero();
	}

	// 5
	@Test
	void aDeclinedChargeLeavesTheSubscriptionPastDueAndThePeriodWhereItWas() {
		var sub = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END);
		gateway.declining.add(customer.getId());
		clock.set(PERIOD_END);

		var result = drain();

		assertThat(result.declined()).containsExactly(sub.getId());
		assertThat(status(sub)).isEqualTo("PAST_DUE");
		assertThat(periodEnd(sub)).isEqualTo(PERIOD_END);
		var orders = orders(sub);
		assertThat(orders).extracting(OrderRow::amountCents, OrderRow::status).containsExactly(tuple(4900L, "FAILED"));
		assertThat(renewals(sub)).containsExactly(
				new RenewalRow(pro.getId(), PERIOD_END, NEXT_END, 4900, "USD", "FAILED", orders.get(0).id()));

		drain(); // PAST_DUE is not renewed (and not retried) by the job

		assertThat(orders(sub)).hasSize(1);
		assertThat(renewals(sub)).hasSize(1);
		assertThat(gateway.calls(customer.getId())).isEqualTo(1);
	}

	// 6
	@Test
	void onlyActiveSubscriptionsAreRenewed() {
		var trialing = subscription(pro, Subscription.Status.TRIALING, PERIOD_END);
		var pastDue = subscription(pro, Subscription.Status.PAST_DUE, PERIOD_END);
		var canceled = subscription(pro, Subscription.Status.CANCELED, PERIOD_END);
		clock.set(PERIOD_END.plusSeconds(60));

		var result = drain();

		for (var sub : List.of(trialing, pastDue, canceled)) {
			assertThat(result.renewed()).doesNotContain(sub.getId());
			assertThat(renewals(sub)).isEmpty();
			assertThat(orders(sub)).isEmpty();
			assertThat(periodEnd(sub)).isEqualTo(PERIOD_END);
		}
		assertThat(status(trialing)).isEqualTo("TRIALING");
		assertThat(status(pastDue)).isEqualTo("PAST_DUE");
		assertThat(status(canceled)).isEqualTo("CANCELED");
	}

	// 7a
	@Test
	void aYearlyPlanMovesThePeriodOneYear() {
		var yearly = plan("pro-yearly", 49000, BillingInterval.YEAR);
		var sub = subscription(yearly, Subscription.Status.ACTIVE, PERIOD_END);
		clock.set(Instant.parse("2020-02-01T00:00:00Z"));

		drain();

		var nextYear = Instant.parse("2021-01-31T00:00:00Z");
		assertThat(renewals(sub)).extracting(RenewalRow::newPeriodEnd, RenewalRow::amountCents)
			.containsExactly(tuple(nextYear, 49000L));
		assertThat(periodEnd(sub)).isEqualTo(nextYear);
	}

	// 7b
	@Test
	void monthEndDriftsWithoutABillingAnchor() {
		var sub = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END); // Jan 31
		clock.set(Instant.parse("2020-03-01T00:00:00Z"));

		drain();

		// Jan 31 -> Feb 29 -> Mar 29 (not Mar 31): each period is the previous end plus one month.
		var mar29 = Instant.parse("2020-03-29T00:00:00Z");
		assertThat(renewals(sub)).extracting(RenewalRow::periodEnd, RenewalRow::newPeriodEnd)
			.containsExactly(tuple(PERIOD_END, NEXT_END), tuple(NEXT_END, mar29));
		assertThat(periodEnd(sub)).isEqualTo(mar29);
	}

	// 8
	@Test
	void aSubscriptionThreePeriodsBehindIsChargedOncePerPeriod() {
		var sub = subscription(pro, Subscription.Status.ACTIVE, Instant.parse("2020-01-15T00:00:00Z"));
		clock.set(Instant.parse("2020-04-01T00:00:00Z"));

		var result = drain();

		assertThat(result.renewed()).filteredOn(sub.getId()::equals).hasSize(3);
		assertThat(renewals(sub)).extracting(RenewalRow::periodEnd)
			.containsExactly(Instant.parse("2020-01-15T00:00:00Z"), Instant.parse("2020-02-15T00:00:00Z"),
					Instant.parse("2020-03-15T00:00:00Z"));
		assertThat(orders(sub)).extracting(OrderRow::status).containsExactly("PAID", "PAID", "PAID");
		assertThat(periodEnd(sub)).isEqualTo(Instant.parse("2020-04-15T00:00:00Z"));
		assertThat(gateway.calls(customer.getId())).isEqualTo(3);
	}

	// 9
	@Test
	void aFreePlanRenewsWithoutAChargeOrAnOrder() {
		var free = plan("free", 0, BillingInterval.MONTH);
		var sub = subscription(free, Subscription.Status.ACTIVE, PERIOD_END);
		clock.set(PERIOD_END);

		var result = drain();

		assertThat(result.renewed()).containsExactly(sub.getId());
		assertThat(renewals(sub))
			.containsExactly(new RenewalRow(free.getId(), PERIOD_END, NEXT_END, 0, "USD", "PAID", null));
		assertThat(orders(sub)).isEmpty();
		assertThat(periodEnd(sub)).isEqualTo(NEXT_END);
		assertThat(gateway.calls(customer.getId())).isZero();
	}

	// 10
	@Test
	void twoRunnersAtOnceChargeAPeriodOnce() throws Exception {
		var sub = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END);
		clock.set(PERIOD_END);
		gateway.meetTwiceFor(customer.getId()); // if both runners could charge, they would meet here
		var start = new CountDownLatch(1);
		var pool = Executors.newFixedThreadPool(2);
		try {
			var first = pool.submit(() -> {
				start.await();
				return job.runOnce();
			});
			var second = pool.submit(() -> {
				start.await();
				return job.runOnce();
			});
			start.countDown();
			first.get(30, TimeUnit.SECONDS);
			second.get(30, TimeUnit.SECONDS);
		}
		finally {
			pool.shutdownNow();
		}

		assertThat(gateway.calls(customer.getId())).isEqualTo(1);
		assertThat(renewals(sub)).hasSize(1);
		assertThat(orders(sub)).hasSize(1);
		assertThat(periodEnd(sub)).isEqualTo(NEXT_END);
	}

	// 11
	@Test
	void theDatabaseRefusesASecondRenewalOfTheSamePeriod() {
		var sub = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END);
		insertFreeRenewal(sub, PERIOD_END);

		assertThatThrownBy(() -> insertFreeRenewal(sub, PERIOD_END))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("renewal_one_per_period");
	}

	// 12
	@Test
	void aFailureAfterTheOrderIsWrittenRollsBackThatSubscriptionAloneAndTheRunGoesOn() {
		var broken = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END);
		insertFreeRenewal(broken, PERIOD_END); // the job's renewal insert for this period will be refused
		var healthy = subscription(pro, Subscription.Status.ACTIVE, PERIOD_END.plusSeconds(1));
		clock.set(PERIOD_END.plusSeconds(1));

		var result = drain();

		assertThat(result.failed()).contains(broken.getId());
		assertThat(orders(broken)).isEmpty(); // its order insert was rolled back with the rest
		assertThat(renewals(broken)).hasSize(1); // only the row inserted above
		assertThat(periodEnd(broken)).isEqualTo(PERIOD_END);
		assertThat(status(broken)).isEqualTo("ACTIVE");
		assertThat(result.renewed()).contains(healthy.getId());
		assertThat(periodEnd(healthy)).isEqualTo(NEXT_END.plusSeconds(1));
	}

	// --- helpers (13: every assertion reads this test's own rows) ---

	/** Runs until a run renews and declines nothing; returns everything the runs did. */
	private Run drain() {
		var renewed = new ArrayList<UUID>();
		var declined = new ArrayList<UUID>();
		var failed = new ArrayList<UUID>();
		for (int i = 0; i < 20; i++) {
			var result = job.runOnce();
			renewed.addAll(result.renewed());
			declined.addAll(result.declined());
			failed.addAll(result.failed());
			if (result.renewed().isEmpty() && result.declined().isEmpty()) {
				break;
			}
		}
		return new Run(renewed, declined, failed);
	}

	private void drainPlanChanges() {
		for (int i = 0; i < 20; i++) {
			var result = planChangeJob.runOnce();
			if (result.applied().isEmpty() && result.skipped().isEmpty()) {
				break;
			}
		}
	}

	private Plan plan(String name, long cents, BillingInterval interval) {
		return plans.save(new Plan(name + "-" + run, name, cents, "USD", interval));
	}

	private Subscription subscription(Plan plan, Subscription.Status status, Instant periodEnd) {
		return subscriptions.save(new Subscription(customer, plan, status, periodEnd));
	}

	private void scheduleChange(Subscription sub, Plan from, Plan to, Instant effectiveAt) {
		var ticket = "T-" + UUID.randomUUID();
		jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
			.param("t", ticket)
			.param("c", customer.getId())
			.update();
		jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, ticket_id)
				VALUES (:c, :s, :from, :to, 'DOWNGRADE', 'SCHEDULED', :effective, 0, :t)""")
			.param("c", customer.getId())
			.param("s", sub.getId())
			.param("from", from.getId())
			.param("to", to.getId())
			.param("effective", utc(effectiveAt))
			.param("t", ticket)
			.update();
	}

	private void insertFreeRenewal(Subscription sub, Instant periodEnd) {
		jdbc.sql("""
				INSERT INTO renewal (id, customer_id, subscription_id, plan_id, period_end, new_period_end,
				    amount_cents, currency, status)
				VALUES (:id, :c, :s, :p, :end, :next, 0, 'USD', 'PAID')""")
			.param("id", UUID.randomUUID())
			.param("c", customer.getId())
			.param("s", sub.getId())
			.param("p", pro.getId())
			.param("end", utc(periodEnd))
			.param("next", utc(periodEnd.plusSeconds(86_400)))
			.update();
	}

	private List<RenewalRow> renewals(Subscription sub) {
		return jdbc.sql("""
				SELECT plan_id, period_end, new_period_end, amount_cents, currency, status, order_id
				FROM renewal WHERE subscription_id = :s ORDER BY period_end""")
			.param("s", sub.getId())
			.query((rs, row) -> new RenewalRow(rs.getObject(1, UUID.class),
					rs.getObject(2, OffsetDateTime.class).toInstant(),
					rs.getObject(3, OffsetDateTime.class).toInstant(), rs.getLong(4), rs.getString(5),
					rs.getString(6), rs.getObject(7, UUID.class)))
			.list();
	}

	private List<OrderRow> orders(Subscription sub) {
		return jdbc.sql("""
				SELECT id, amount_cents, currency, status FROM customer_order
				WHERE subscription_id = :s ORDER BY created_at, id""")
			.param("s", sub.getId())
			.query((rs, row) -> new OrderRow(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3),
					rs.getString(4)))
			.list();
	}

	private Instant periodEnd(Subscription sub) {
		return jdbc.sql("SELECT current_period_end FROM subscription WHERE id = :id")
			.param("id", sub.getId())
			.query(OffsetDateTime.class)
			.single()
			.toInstant();
	}

	private String status(Subscription sub) {
		return jdbc.sql("SELECT status FROM subscription WHERE id = :id")
			.param("id", sub.getId())
			.query(String.class)
			.single();
	}

	private static OffsetDateTime utc(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
