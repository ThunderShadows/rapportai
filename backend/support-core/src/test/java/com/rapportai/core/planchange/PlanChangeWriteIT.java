package com.rapportai.core.planchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.jayway.jsonpath.JsonPath;
import com.rapportai.core.approval.ApprovalWriteService;
import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.plan.Plan;
import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.plan.PlanRepository;
import com.rapportai.core.subscription.Subscription;
import com.rapportai.core.subscription.SubscriptionRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;
import com.rapportai.core.testsupport.SettableClock;

/**
 * change_plan (approval always required): POST /api/v1/me/plan-changes carries out an APPROVED
 * approval exactly once. Key = ticket + change_plan + approval id. Locks: approval, then subscription.
 * An upgrade applies at once with a prorated PAID order; a downgrade or same price is SCHEDULED.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlanChangeWriteIT extends PostgresContainerSupport {

	@TestConfiguration
	static class FixedTime {

		@Bean
		@Primary
		SettableClock settableClock() {
			return new SettableClock();
		}
	}

	// The monthly period ending PERIOD_END started 2026-12-31: 31 days.
	private static final Instant PERIOD_START = Instant.parse("2026-12-31T00:00:00Z");

	private static final Instant PERIOD_END = Instant.parse("2027-01-31T00:00:00Z");

	private static final Instant HALFWAY = Instant.parse("2027-01-15T12:00:00Z");

	@Autowired
	Environment env;

	@Autowired
	CustomerRepository customers;

	@Autowired
	PlanRepository plans;

	@Autowired
	SubscriptionRepository subscriptions;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	ApprovalWriteService approvalService;

	@Autowired
	DataSource dataSource;

	@Autowired
	SettableClock clock;

	private final HttpClient http = HttpClient.newHttpClient();

	private Customer customer;

	private Customer other;

	private String basic; // 900 USD monthly

	private String pro; // 4900 USD monthly, the subscription's plan

	private String proPlus; // 4900 USD monthly, same price as pro

	private String basicEur; // cheaper than pro, but in EUR

	private String basicYearly; // cheaper than pro, but billed yearly

	private String team; // 9900 USD monthly

	private String teamEur; // 9900 EUR monthly

	private String teamYearly; // 99000 USD yearly

	private Plan proPlan;

	private String subscription; // ACTIVE on pro, period ends PERIOD_END

	private String ticket;

	@BeforeEach
	void seed() {
		var run = UUID.randomUUID();
		customer = customers.save(new Customer("a-" + run + "@example.com", "Customer A"));
		other = customers.save(new Customer("b-" + run + "@example.com", "Customer B"));
		basic = plan("basic-" + run, "Basic", 900, "USD", BillingInterval.MONTH).getCode();
		proPlan = plan("pro-" + run, "Pro", 4900, "USD", BillingInterval.MONTH);
		pro = proPlan.getCode();
		proPlus = plan("pro-plus-" + run, "Pro Plus", 4900, "USD", BillingInterval.MONTH).getCode();
		team = plan("team-" + run, "Team", 9900, "USD", BillingInterval.MONTH).getCode();
		teamEur = plan("team-eur-" + run, "Team EUR", 9900, "EUR", BillingInterval.MONTH).getCode();
		teamYearly = plan("team-yearly-" + run, "Team Yearly", 99000, "USD", BillingInterval.YEAR).getCode();
		basicEur = plan("basic-eur-" + run, "Basic EUR", 900, "EUR", BillingInterval.MONTH).getCode();
		basicYearly = plan("basic-yearly-" + run, "Basic Yearly", 900, "USD", BillingInterval.YEAR).getCode();
		subscription = newSubscription(customer, Subscription.Status.ACTIVE);
		ticket = newTicket(customer);
		clock.set(HALFWAY);
	}

	// --- upgrade: applied at once, prorated charge ---

	@Test
	void upgradeHalfwayThroughThePeriodAppliesAtOnceAndChargesHalfTheDifference() throws Exception {
		var approval = approved(ticket, subscription, team);

		var response = change(ticket, approval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(JsonPath.<String>read(response.body(), "$.planChangeId")).isNotBlank();
		assertThat(JsonPath.<String>read(response.body(), "$.ticketId")).isEqualTo(ticket);
		assertThat(JsonPath.<String>read(response.body(), "$.approvalId")).isEqualTo(approval);
		assertThat(JsonPath.<String>read(response.body(), "$.subscriptionId")).isEqualTo(subscription);
		assertThat(JsonPath.<String>read(response.body(), "$.fromPlanCode")).isEqualTo(pro);
		assertThat(JsonPath.<String>read(response.body(), "$.toPlanCode")).isEqualTo(team);
		assertThat(JsonPath.<String>read(response.body(), "$.toPlanName")).isEqualTo("Team");
		assertThat(JsonPath.<String>read(response.body(), "$.direction")).isEqualTo("UPGRADE");
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("APPLIED");
		assertThat(Instant.parse(JsonPath.read(response.body(), "$.effectiveAt"))).isEqualTo(HALFWAY);
		assertThat(JsonPath.<Integer>read(response.body(), "$.prorationCents")).isEqualTo(2500);
		var orderId = JsonPath.<String>read(response.body(), "$.orderId");
		assertThat(orderId).isNotBlank();
		assertThat(subscriptionPlan(subscription)).isEqualTo(team);
		assertThat(jdbc.sql("SELECT amount_cents || '|' || currency || '|' || status || '|' || subscription_id "
				+ "FROM customer_order WHERE id = :id").param("id", UUID.fromString(orderId)).query(String.class).single())
			.isEqualTo("2500|USD|PAID|" + subscription);
		assertThat(jdbc.sql("SELECT direction || '|' || status || '|' || proration_cents || '|' || order_id || '|' "
				+ "|| ticket_id || '|' || approval_id FROM plan_change WHERE subscription_id = :s")
			.param("s", UUID.fromString(subscription))
			.query(String.class)
			.single()).isEqualTo("UPGRADE|APPLIED|2500|" + orderId + "|" + ticket + "|" + approval);
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");
		assertThat(keyRows(approval)).isEqualTo(1);
	}

	@Test
	void upgradeAtTheStartOfThePeriodChargesTheWholeDifference() throws Exception {
		clock.set(PERIOD_START);
		var approval = approved(ticket, subscription, team);

		var response = change(ticket, approval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(response.body(), "$.prorationCents")).isEqualTo(5000);
		assertThat(ordersFor(subscription)).isEqualTo(1);
	}

	@Test
	void upgradeWithOneSecondLeftRoundsDownToZeroAndCreatesNoOrder() throws Exception {
		clock.set(PERIOD_END.minusSeconds(1));
		var approval = approved(ticket, subscription, team);

		var response = change(ticket, approval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(response.body(), "$.prorationCents")).isZero();
		assertThat(JsonPath.<Object>read(response.body(), "$.orderId")).isNull();
		assertThat(ordersFor(subscription)).isZero();
		assertThat(subscriptionPlan(subscription)).isEqualTo(team); // still applied
	}

	// --- downgrade and same price: scheduled, plan unchanged ---

	@ParameterizedTest
	@ValueSource(strings = { "downgrade", "samePrice" })
	void downgradeOrSamePriceIsScheduledForThePeriodEndAndThePlanIsUnchanged(String kind) throws Exception {
		var target = kind.equals("downgrade") ? basic : proPlus;
		var approval = approved(ticket, subscription, target);

		var response = change(ticket, approval, subscription, target);

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(JsonPath.<String>read(response.body(), "$.direction"))
			.isEqualTo(kind.equals("downgrade") ? "DOWNGRADE" : "SAME_PRICE");
		assertThat(JsonPath.<String>read(response.body(), "$.toPlanName"))
			.isEqualTo(kind.equals("downgrade") ? "Basic" : "Pro Plus");
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("SCHEDULED");
		assertThat(Instant.parse(JsonPath.read(response.body(), "$.effectiveAt"))).isEqualTo(PERIOD_END);
		assertThat(JsonPath.<Integer>read(response.body(), "$.prorationCents")).isZero();
		assertThat(JsonPath.<Object>read(response.body(), "$.orderId")).isNull();
		assertThat(subscriptionPlan(subscription)).isEqualTo(pro);
		assertThat(ordersFor(subscription)).isZero();
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");
	}

	// --- replays: the backend changes exactly once ---

	@Test
	void sameRequestTwiceChangesOnceAndReplaysTheStoredResponse() throws Exception {
		var approval = approved(ticket, subscription, team);

		var first = change(ticket, approval, subscription, team);
		var second = change(ticket, approval, subscription, team);

		assertThat(second.statusCode()).isEqualTo(201);
		assertThat(second.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(JsonPath.<String>read(second.body(), "$.toPlanName")).isEqualTo("Team");
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(ordersFor(subscription)).isEqualTo(1);
	}

	@Test
	void replayAfterTheApprovalIsExecutedAndTimeMovedReturnsTheStored201() throws Exception {
		var approval = approved(ticket, subscription, team);
		var first = change(ticket, approval, subscription, team);
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");
		clock.set(HALFWAY.plus(1, ChronoUnit.DAYS)); // a recomputed charge would differ

		var replay = change(ticket, approval, subscription, team);

		assertThat(replay.statusCode()).isEqualTo(201);
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(replay.body()).isEqualTo(first.body());
	}

	@Test
	void concurrentDuplicatesChangeExactlyOnce() throws Exception {
		var approval = approved(ticket, subscription, team);

		var statuses = race(8, () -> change(ticket, approval, subscription, team));

		assertThat(statuses).containsOnly(201);
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(ordersFor(subscription)).isEqualTo(1);
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");
	}

	// --- the same approval with a different body is refused by the key ---

	@ParameterizedTest
	@ValueSource(strings = { "plan", "subscription" })
	void sameApprovalWithADifferentBodyIsRefusedByTheKey(String changed) throws Exception {
		var approval = approved(ticket, subscription, team);
		assertThat(change(ticket, approval, subscription, team).statusCode()).isEqualTo(201);
		var otherSubscription = newSubscription(customer, Subscription.Status.ACTIVE);

		var response = changed.equals("plan") ? change(ticket, approval, subscription, basic)
				: change(ticket, approval, otherSubscription, team);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(response.body()).contains("Idempotency key reused");
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(planChanges(otherSubscription)).isZero();
		assertThat(subscriptionPlan(otherSubscription)).isEqualTo(pro);
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");
		assertThat(keyRows(approval)).isEqualTo(1);
	}

	// --- the request must be exactly what was approved ---

	@ParameterizedTest
	@ValueSource(strings = { "plan", "subscription" })
	void requestThatDiffersFromTheApprovalIs409AndStoresNothing(String changed) throws Exception {
		var approval = approved(ticket, subscription, team);
		var otherSubscription = newSubscription(customer, Subscription.Status.ACTIVE);

		var response = changed.equals("plan") ? change(ticket, approval, subscription, basic)
				: change(ticket, approval, otherSubscription, team);

		assertThat(response.statusCode()).isEqualTo(409);
		assertNothingChanged(approval, "APPROVED");
		assertThat(subscriptionPlan(otherSubscription)).isEqualTo(pro);
		assertThat(planChanges(otherSubscription)).isZero();
		assertThat(change(ticket, approval, subscription, team).statusCode()).isEqualTo(201);
	}

	// --- only an APPROVED approval inside its expiry can be carried out ---

	@ParameterizedTest
	@ValueSource(strings = { "PENDING", "REJECTED", "EXECUTED", "APPROVED_PAST_EXPIRY", "PENDING_PAST_EXPIRY" })
	void approvalThatCannotBeCarriedOutIs409AndChangesNothing(String state) throws Exception {
		var approval = requested(ticket, subscription, team);
		switch (state) {
			case "REJECTED" -> decide(approval, "reject");
			case "EXECUTED" -> {
				decide(approval, "approve");
				jdbc.sql("UPDATE approval SET status = 'EXECUTED' WHERE id = :id")
					.param("id", UUID.fromString(approval))
					.update();
			}
			case "APPROVED_PAST_EXPIRY" -> {
				decide(approval, "approve");
				pushPastExpiry(approval);
			}
			case "PENDING_PAST_EXPIRY" -> pushPastExpiry(approval);
			default -> {
			}
		}
		var before = approvalStatus(approval);

		var response = change(ticket, approval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(response.headers().firstValue("Content-Type"))
			.hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
		assertNothingChanged(approval, before);
	}

	// --- subscription and plan rules support-core enforces whatever was approved ---

	@ParameterizedTest
	@ValueSource(strings = { "CANCELED", "PAST_DUE" })
	void subscriptionThatCannotChangeIs409(String status) throws Exception {
		var approval = approved(ticket, subscription, team);
		jdbc.sql("UPDATE subscription SET status = :s WHERE id = :id")
			.param("s", status)
			.param("id", UUID.fromString(subscription))
			.update();

		var response = change(ticket, approval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(409);
		assertNothingChanged(approval, "APPROVED");
	}

	@Test
	void changeToTheCurrentPlanIs409() throws Exception {
		var approval = approved(ticket, subscription, pro);

		var response = change(ticket, approval, subscription, pro);

		assertThat(response.statusCode()).isEqualTo(409);
		assertNothingChanged(approval, "APPROVED");
	}

	@Test
	void subscriptionWithAScheduledChangeIs409() throws Exception {
		var first = approved(ticket, subscription, basic);
		assertThat(change(ticket, first, subscription, basic).statusCode()).isEqualTo(201);
		var secondTicket = newTicket(customer);
		var second = approved(secondTicket, subscription, team);

		var response = change(secondTicket, second, subscription, team);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(subscriptionPlan(subscription)).isEqualTo(pro);
		assertThat(ordersFor(subscription)).isZero();
		assertThat(approvalStatus(second)).isEqualTo("APPROVED");
		assertThat(keyRows(second)).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = { "currency", "interval" })
	void planWithADifferentCurrencyOrIntervalIs409(String kind) throws Exception {
		var target = kind.equals("currency") ? teamEur : teamYearly;
		var approval = approved(ticket, subscription, target);

		var response = change(ticket, approval, subscription, target);

		assertThat(response.statusCode()).isEqualTo(409);
		assertNothingChanged(approval, "APPROVED");
	}

	@ParameterizedTest
	@ValueSource(strings = { "periodEnded", "periodTooFarAway" })
	void upgradeOutsideTheCurrentPeriodIs409(String kind) throws Exception {
		clock.set(kind.equals("periodEnded") ? PERIOD_END : PERIOD_START.minusSeconds(1));
		var approval = approved(ticket, subscription, team);

		var response = change(ticket, approval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(409);
		assertNothingChanged(approval, "APPROVED");
	}

	// --- races: the subscription lock serializes different approvals ---

	/**
	 * Four approvals (different tickets, so different keys) to move the same subscription to team, all
	 * at once. Only the subscription lock stops each from reading "still on pro" and charging again.
	 */
	@Test
	void approvalsForTheSameSubscriptionRacingOnlyOneChanges() throws Exception {
		var approvals = new ArrayList<String>();
		var calls = new ArrayList<Call>();
		for (int i = 0; i < 4; i++) {
			var t = i == 0 ? ticket : newTicket(customer);
			var a = approved(t, subscription, team);
			approvals.add(a);
			calls.add(() -> change(t, a, subscription, team));
		}

		var statuses = race(calls.size(), calls);

		assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409, 409);
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(ordersFor(subscription)).isEqualTo(1);
		assertThat(approvals.stream().mapToInt(this::keyRows).sum()).isEqualTo(1);
		assertThat(approvals.stream().map(this::approvalStatus).toList())
			.containsExactlyInAnyOrder("EXECUTED", "APPROVED", "APPROVED", "APPROVED");
	}

	/**
	 * Deterministic version: the test holds the subscription lock and moves it to team without
	 * committing. The request must wait, then see team and refuse (already on that plan). Without FOR
	 * UPDATE it reads the old plan and charges an upgrade on every run.
	 */
	@Test
	void changeWaitsForTheSubscriptionLockAndSeesTheCommittedPlan() throws Exception {
		var approval = approved(ticket, subscription, team);
		try (var holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			try (var lock = holder.prepareStatement("SELECT 1 FROM subscription WHERE id = ? FOR UPDATE");
					var move = holder.prepareStatement(
							"UPDATE subscription SET plan_id = (SELECT id FROM plan WHERE code = ?) WHERE id = ?")) {
				lock.setObject(1, UUID.fromString(subscription));
				lock.executeQuery().close();
				move.setString(1, team);
				move.setObject(2, UUID.fromString(subscription));
				move.executeUpdate();
			}
			ExecutorService pool = Executors.newSingleThreadExecutor();
			try {
				var pending = pool.submit(() -> change(ticket, approval, subscription, team));
				awaitBlockedOnALock();
				holder.commit();

				assertThat(pending.get().statusCode()).isEqualTo(409);
			}
			finally {
				pool.shutdownNow();
			}
		}
		assertThat(ordersFor(subscription)).isZero();
		assertThat(planChanges(subscription)).isZero();
		assertThat(approvalStatus(approval)).isEqualTo("APPROVED");
		assertThat(keyRows(approval)).isZero();
	}

	// --- no approval: a downgrade or same-price change is scheduled without one (6b) ---

	@ParameterizedTest
	@ValueSource(strings = { "downgrade", "samePrice" })
	void withoutAnApprovalADowngradeOrSamePriceChangeIsScheduled(String kind) throws Exception {
		var target = kind.equals("downgrade") ? basic : proPlus;

		var response = changeWithoutApproval(ticket, subscription, target);

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(JsonPath.<String>read(response.body(), "$.ticketId")).isEqualTo(ticket);
		assertThat(JsonPath.<Object>read(response.body(), "$.approvalId")).isNull();
		assertThat(JsonPath.<String>read(response.body(), "$.subscriptionId")).isEqualTo(subscription);
		assertThat(JsonPath.<String>read(response.body(), "$.toPlanCode")).isEqualTo(target);
		assertThat(JsonPath.<String>read(response.body(), "$.direction"))
			.isEqualTo(kind.equals("downgrade") ? "DOWNGRADE" : "SAME_PRICE");
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("SCHEDULED");
		assertThat(Instant.parse(JsonPath.read(response.body(), "$.effectiveAt"))).isEqualTo(PERIOD_END);
		assertThat(JsonPath.<Integer>read(response.body(), "$.prorationCents")).isZero();
		assertThat(JsonPath.<Object>read(response.body(), "$.orderId")).isNull();
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(jdbc.sql("SELECT count(*) FROM plan_change WHERE subscription_id = :s AND approval_id IS NULL")
			.param("s", UUID.fromString(subscription))
			.query(Integer.class)
			.single()).isEqualTo(1);
		assertThat(ordersFor(subscription)).isZero();
		assertThat(subscriptionPlan(subscription)).isEqualTo(pro);
		assertThat(keyRows(subscription)).isEqualTo(1); // key: ticket + change_plan + subscription id
	}

	@Test
	void anExplicitNullApprovalIdIsTheSameAsLeavingItOut() throws Exception {
		var json = "{\"ticketId\":\"" + ticket + "\",\"approvalId\":null,\"subscriptionId\":\"" + subscription
				+ "\",\"planCode\":\"" + basic + "\"}";

		var explicit = post(customer, json);
		var omitted = changeWithoutApproval(ticket, subscription, basic);

		assertThat(explicit.statusCode()).isEqualTo(201);
		assertThat(omitted.statusCode()).isEqualTo(201);
		assertThat(omitted.headers().firstValue("Idempotent-Replayed")).contains("true"); // the same request
		assertThat(omitted.body()).isEqualTo(explicit.body());
		assertThat(planChanges(subscription)).isEqualTo(1);
	}

	@Test
	void withoutAnApprovalAnUpgradeIs409AndStoresNothing() throws Exception {
		var response = changeWithoutApproval(ticket, subscription, team);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(planChanges(subscription)).isZero();
		assertThat(ordersFor(subscription)).isZero();
		assertThat(subscriptionPlan(subscription)).isEqualTo(pro);
		assertThat(keyRows(subscription)).isZero();
	}

	@Test
	void withoutAnApprovalTheSameRequestTwiceChangesOnceAndReplays() throws Exception {
		var first = changeWithoutApproval(ticket, subscription, basic);
		var second = changeWithoutApproval(ticket, subscription, basic);

		assertThat(second.statusCode()).isEqualTo(201);
		assertThat(second.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(planChanges(subscription)).isEqualTo(1);
	}

	@Test
	void withoutAnApprovalConcurrentDuplicatesChangeExactlyOnce() throws Exception {
		var statuses = race(8, () -> changeWithoutApproval(ticket, subscription, basic));

		assertThat(statuses).containsOnly(201);
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(keyRows(subscription)).isEqualTo(1);
	}

	@Test
	void withoutAnApprovalTheSameTicketAndSubscriptionWithAnotherPlanIsRefusedByTheKey() throws Exception {
		assertThat(changeWithoutApproval(ticket, subscription, basic).statusCode()).isEqualTo(201);

		var response = changeWithoutApproval(ticket, subscription, proPlus);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(response.body()).contains("Idempotency key reused");
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(keyRows(subscription)).isEqualTo(1);
	}

	/** The key is ticket + change_plan + subscription id: one ticket can change two subscriptions. */
	@Test
	void withoutAnApprovalOneTicketCanChangeTwoSubscriptions() throws Exception {
		var secondSubscription = newSubscription(customer, Subscription.Status.ACTIVE);

		var first = changeWithoutApproval(ticket, subscription, basic);
		var second = changeWithoutApproval(ticket, secondSubscription, proPlus);

		assertThat(first.statusCode()).isEqualTo(201);
		assertThat(second.statusCode()).isEqualTo(201);
		assertThat(second.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(planChanges(secondSubscription)).isEqualTo(1);
		assertThat(keyRows(subscription)).isEqualTo(1);
		assertThat(keyRows(secondSubscription)).isEqualTo(1);
	}

	@Test
	void withoutAnApprovalASubscriptionWithAScheduledChangeIs409() throws Exception {
		assertThat(changeWithoutApproval(ticket, subscription, basic).statusCode()).isEqualTo(201);
		var secondTicket = newTicket(customer);

		var response = changeWithoutApproval(secondTicket, subscription, proPlus);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(planChanges(subscription)).isEqualTo(1);
		assertThat(keyRows(subscription)).isEqualTo(1); // the second ticket's key rolled back
	}

	/**
	 * The test holds the subscription lock and moves it to basic without committing. The request to
	 * move to basic must wait, then see basic and refuse (already on that plan). Without FOR UPDATE it
	 * reads pro and schedules a downgrade.
	 */
	@Test
	void withoutAnApprovalTheChangeWaitsForTheSubscriptionLockAndSeesTheCommittedPlan() throws Exception {
		try (var holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			try (var lock = holder.prepareStatement("SELECT 1 FROM subscription WHERE id = ? FOR UPDATE");
					var move = holder.prepareStatement(
							"UPDATE subscription SET plan_id = (SELECT id FROM plan WHERE code = ?) WHERE id = ?")) {
				lock.setObject(1, UUID.fromString(subscription));
				lock.executeQuery().close();
				move.setString(1, basic);
				move.setObject(2, UUID.fromString(subscription));
				move.executeUpdate();
			}
			ExecutorService pool = Executors.newSingleThreadExecutor();
			try {
				var pending = pool.submit(() -> changeWithoutApproval(ticket, subscription, basic));
				awaitBlockedOnALock();
				holder.commit();

				assertThat(pending.get().statusCode()).isEqualTo(409);
			}
			finally {
				pool.shutdownNow();
			}
		}
		assertThat(planChanges(subscription)).isZero();
		assertThat(keyRows(subscription)).isZero();
	}

	@Test
	void withoutAnApprovalAnotherCustomersTicketIs404() throws Exception {
		var response = changeWithoutApprovalAs(other, ticket, subscription, basic);

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(planChanges(subscription)).isZero();
		assertThat(keyRows(subscription)).isZero();
	}

	@Test
	void withoutAnApprovalAnotherCustomersSubscriptionIs404() throws Exception {
		var theirSubscription = newSubscription(other, Subscription.Status.ACTIVE);

		var response = changeWithoutApproval(ticket, theirSubscription, basic);

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(planChanges(theirSubscription)).isZero();
		assertThat(subscriptionPlan(theirSubscription)).isEqualTo(pro);
		assertThat(keyRows(theirSubscription)).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = { "CANCELED", "PAST_DUE" })
	void withoutAnApprovalASubscriptionThatCannotChangeIs409(String status) throws Exception {
		jdbc.sql("UPDATE subscription SET status = :s WHERE id = :id")
			.param("s", status)
			.param("id", UUID.fromString(subscription))
			.update();

		var response = changeWithoutApproval(ticket, subscription, basic);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(planChanges(subscription)).isZero();
		assertThat(keyRows(subscription)).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = { "currency", "interval", "periodEnded" })
	void withoutAnApprovalAPlanOrPeriodThatDoesNotLineUpIs409(String kind) throws Exception {
		var target = switch (kind) {
			case "currency" -> basicEur;
			case "interval" -> basicYearly;
			default -> basic;
		};
		if (kind.equals("periodEnded")) {
			clock.set(PERIOD_END);
		}

		var response = changeWithoutApproval(ticket, subscription, target);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(planChanges(subscription)).isZero();
		assertThat(subscriptionPlan(subscription)).isEqualTo(pro);
		assertThat(keyRows(subscription)).isZero();
	}

	// --- tenant boundary: missing and another customer's look the same ---

	@Test
	void anotherCustomersApprovalIs404() throws Exception {
		var approval = approved(ticket, subscription, team);
		var theirTicket = newTicket(other);
		var theirSubscription = newSubscription(other, Subscription.Status.ACTIVE);

		var response = changeAs(other, theirTicket, approval, theirSubscription, team);

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(approvalStatus(approval)).isEqualTo("APPROVED");
		assertThat(subscriptionPlan(theirSubscription)).isEqualTo(pro);
	}

	@Test
	void anotherCustomersTicketIs404() throws Exception {
		var approval = approved(ticket, subscription, team);

		var response = changeAs(other, ticket, approval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(404);
		assertNothingChanged(approval, "APPROVED");
	}

	@Test
	void anotherCustomersSubscriptionIs404() throws Exception {
		var approval = approved(ticket, subscription, team);
		var theirSubscription = newSubscription(other, Subscription.Status.ACTIVE);

		var response = change(ticket, approval, theirSubscription, team);

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(subscriptionPlan(theirSubscription)).isEqualTo(pro);
		assertNothingChanged(approval, "APPROVED");
	}

	@Test
	void approvalOfAnotherTicketIs404() throws Exception {
		var approval = approved(ticket, subscription, team);
		var otherTicket = newTicket(customer);

		var response = change(otherTicket, approval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(404);
		assertNothingChanged(approval, "APPROVED"); // the 404 inside the key rolled the key row back
	}

	@Test
	void refundApprovalIsNotAPlanChangeApproval() throws Exception {
		var order = jdbc.sql("""
				INSERT INTO customer_order (customer_id, subscription_id, amount_cents, currency, status)
				VALUES (:c, :s, 4900, 'USD', 'PAID') RETURNING id::text""")
			.param("c", customer.getId())
			.param("s", UUID.fromString(subscription))
			.query(String.class)
			.single();
		var refundApproval = approve(create(ticket, "issue_refund", order,
				"{\"orderId\":\"" + order + "\",\"amountCents\":4900}"));

		var response = change(ticket, refundApproval, subscription, team);

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(approvalStatus(refundApproval)).isEqualTo("APPROVED");
		assertThat(subscriptionPlan(subscription)).isEqualTo(pro);
		assertThat(planChanges(subscription)).isZero();
	}

	@Test
	void unknownApprovalIs404() throws Exception {
		var response = change(ticket, UUID.randomUUID().toString(), subscription, team);

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(subscriptionPlan(subscription)).isEqualTo(pro);
	}

	// --- shape: 422, nothing stored ---

	@ParameterizedTest
	@ValueSource(strings = { "noSubscription", "noPlan", "blankPlan", "longPlan", "unknownPlan",
			"planNotAString" })
	void invalidBodyIs422(String variant) throws Exception {
		var approval = approved(ticket, subscription, team);
		var json = switch (variant) {
			case "noSubscription" -> "{\"ticketId\":\"" + ticket + "\",\"approvalId\":\"" + approval
					+ "\",\"planCode\":\"" + team + "\"}";
			case "noPlan" -> "{\"ticketId\":\"" + ticket + "\",\"approvalId\":\"" + approval
					+ "\",\"subscriptionId\":\"" + subscription + "\"}";
			case "blankPlan" -> body(ticket, approval, subscription, " ");
			case "longPlan" -> body(ticket, approval, subscription, "p".repeat(129));
			case "unknownPlan" -> body(ticket, approval, subscription, "no-such-plan-" + UUID.randomUUID());
			default -> "{\"ticketId\":\"" + ticket + "\",\"approvalId\":\"" + approval + "\",\"subscriptionId\":\""
					+ subscription + "\",\"planCode\":42}";
		};

		var response = post(customer, json);

		assertThat(response.statusCode()).isEqualTo(422);
		assertNothingChanged(approval, "APPROVED");
	}

	// --- the approval's hash covers ticket, subscription and plan code ---

	@Test
	void approvalHashCoversTicketSubscriptionAndPlan() throws Exception {
		var approval = approved(ticket, subscription, team);
		var stored = jdbc.sql("SELECT request_hash FROM approval WHERE id = :id")
			.param("id", UUID.fromString(approval))
			.query(byte[].class)
			.single();
		var sub = UUID.fromString(subscription);

		assertThat(approvalService.planChangeHash(ticket, sub, team)).isEqualTo(stored);
		assertThat(approvalService.planChangeHash(newTicket(customer), sub, team)).isNotEqualTo(stored);
		assertThat(approvalService.planChangeHash(ticket,
				UUID.fromString(newSubscription(customer, Subscription.Status.ACTIVE)), team))
			.isNotEqualTo(stored);
		assertThat(approvalService.planChangeHash(ticket, sub, basic)).isNotEqualTo(stored);
	}

	// --- the schema backs the rules ---

	@Test
	void databaseAllowsOneChangePerApproval() throws Exception {
		var approval = approved(ticket, subscription, team);
		insertScheduledDirectly(subscription, approval);

		assertThatThrownBy(() -> insertScheduledDirectly(newSubscription(customer, Subscription.Status.ACTIVE),
				approval))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_one_per_approval");
	}

	@Test
	void databaseAllowsOneScheduledChangePerSubscription() throws Exception {
		insertScheduledDirectly(subscription, null);

		assertThatThrownBy(() -> insertScheduledDirectly(subscription, null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_one_scheduled_idx");
	}

	@Test
	void databaseRefusesAnApprovalOfAnotherCustomer() throws Exception {
		var approval = approved(ticket, subscription, team);
		var theirSubscription = newSubscription(other, Subscription.Status.ACTIVE);
		var theirTicket = newTicket(other);

		assertThatThrownBy(() -> jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, ticket_id, approval_id)
				VALUES (:c, :s, (SELECT id FROM plan WHERE code = :from), (SELECT id FROM plan WHERE code = :to),
				    'DOWNGRADE', 'SCHEDULED', now(), 0, :t, :a)""")
			.param("c", other.getId())
			.param("s", UUID.fromString(theirSubscription))
			.param("from", pro)
			.param("to", basic)
			.param("t", theirTicket)
			.param("a", UUID.fromString(approval))
			.update()).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_approval_same_customer_fkey");
	}

	@Test
	void databaseRefusesAScheduledUpgradeOrAChargedSchedule() {
		assertThatThrownBy(() -> insertDirectly(team, "UPGRADE", "SCHEDULED", 0))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_upgrade_iff_applied");
		// A downgrade may now be APPLIED, but only by the scheduled-change job and only with applied_at set.
		assertThatThrownBy(() -> insertDirectly(basic, "DOWNGRADE", "APPLIED", 0))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_applied_at_iff_applied");
		assertThatThrownBy(() -> insertDirectly(basic, "DOWNGRADE", "SCHEDULED", 100))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_scheduled_has_no_charge");
	}

	// --- helpers ---

	private Plan plan(String code, String name, long cents, String currency, BillingInterval interval) {
		return plans.save(new Plan(code, name, cents, currency, interval));
	}

	private String newSubscription(Customer owner, Subscription.Status status) {
		return subscriptions.save(new Subscription(owner, proPlan, status, PERIOD_END)).getId().toString();
	}

	private String newTicket(Customer owner) {
		var id = "T-" + UUID.randomUUID();
		jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
			.param("t", id)
			.param("c", owner.getId())
			.update();
		return id;
	}

	/** Created through the approvals API, then approved with the approver key. */
	private String approved(String ticketId, String subscriptionId, String planCode) throws Exception {
		return approve(requested(ticketId, subscriptionId, planCode));
	}

	private String requested(String ticketId, String subscriptionId, String planCode) throws Exception {
		return create(ticketId, "change_plan", subscriptionId,
				"{\"subscriptionId\":\"" + subscriptionId + "\",\"planCode\":\"" + planCode + "\"}");
	}

	private String create(String ticketId, String action, String targetId, String params) throws Exception {
		var created = send(HttpRequest.newBuilder(uri("/api/v1/me/approvals"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString("{\"ticketId\":\"" + ticketId + "\",\"action\":\"" + action
					+ "\",\"targetId\":\"" + targetId + "\",\"params\":" + params
					+ ",\"reason\":\"Customer asked.\",\"policy\":\"plan-change-policy\"}")));
		assertThat(created.statusCode()).isEqualTo(201);
		return JsonPath.read(created.body(), "$.approvalId");
	}

	private String approve(String approvalId) throws Exception {
		decide(approvalId, "approve");
		return approvalId;
	}

	private void decide(String approvalId, String decision) throws Exception {
		var response = send(HttpRequest.newBuilder(uri("/api/v1/approvals/" + approvalId + "/" + decision))
			.header("X-Approver-Key", APPROVER_API_KEY)
			.header("X-Approver-Id", "alice")
			.POST(HttpRequest.BodyPublishers.noBody()));
		assertThat(response.statusCode()).isEqualTo(200);
	}

	private void pushPastExpiry(String approvalId) {
		jdbc.sql("UPDATE approval SET created_at = now() - interval '4 days', expires_at = now() - interval '1 day' "
				+ "WHERE id = :id").param("id", UUID.fromString(approvalId)).update();
	}

	/** No plan change, no order, the plan unchanged, the approval as before and no key row. */
	private void assertNothingChanged(String approvalId, String approvalStatusBefore) {
		assertThat(planChanges(subscription)).isZero();
		assertThat(ordersFor(subscription)).isZero();
		assertThat(subscriptionPlan(subscription)).isEqualTo(pro);
		assertThat(approvalStatus(approvalId)).isEqualTo(approvalStatusBefore);
		assertThat(keyRows(approvalId)).isZero();
	}

	private HttpResponse<String> change(String ticketId, String approvalId, String subscriptionId,
			String planCode) throws Exception {
		return changeAs(customer, ticketId, approvalId, subscriptionId, planCode);
	}

	private HttpResponse<String> changeAs(Customer as, String ticketId, String approvalId, String subscriptionId,
			String planCode) throws Exception {
		return post(as, body(ticketId, approvalId, subscriptionId, planCode));
	}

	private HttpResponse<String> changeWithoutApproval(String ticketId, String subscriptionId, String planCode)
			throws Exception {
		return changeWithoutApprovalAs(customer, ticketId, subscriptionId, planCode);
	}

	/** No approvalId at all: the no-approval path for a downgrade or same-price change. */
	private HttpResponse<String> changeWithoutApprovalAs(Customer as, String ticketId, String subscriptionId,
			String planCode) throws Exception {
		return post(as, "{\"ticketId\":\"" + ticketId + "\",\"subscriptionId\":\"" + subscriptionId
				+ "\",\"planCode\":\"" + planCode + "\"}");
	}

	private static String body(String ticketId, String approvalId, String subscriptionId, String planCode) {
		return "{\"ticketId\":\"" + ticketId + "\",\"approvalId\":\"" + approvalId + "\",\"subscriptionId\":\""
				+ subscriptionId + "\",\"planCode\":\"" + planCode + "\"}";
	}

	private HttpResponse<String> post(Customer as, String json) throws Exception {
		return send(HttpRequest.newBuilder(uri("/api/v1/me/plan-changes"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", as.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json)));
	}

	private void insertScheduledDirectly(String subscriptionId, String approvalId) {
		var t = approvalId == null ? newTicket(customer) : ticket;
		jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, ticket_id, approval_id)
				VALUES (:c, :s, (SELECT id FROM plan WHERE code = :from), (SELECT id FROM plan WHERE code = :to),
				    'DOWNGRADE', 'SCHEDULED', now(), 0, :t, :a)""")
			.param("c", customer.getId())
			.param("s", UUID.fromString(subscriptionId))
			.param("from", pro)
			.param("to", basic)
			.param("t", t)
			.param("a", approvalId == null ? null : UUID.fromString(approvalId))
			.update();
	}

	private void insertDirectly(String toPlan, String direction, String status, long proration) {
		jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, ticket_id)
				VALUES (:c, :s, (SELECT id FROM plan WHERE code = :from), (SELECT id FROM plan WHERE code = :to),
				    :direction, :status, now(), :proration, :t)""")
			.param("c", customer.getId())
			.param("s", UUID.fromString(subscription))
			.param("from", pro)
			.param("to", toPlan)
			.param("direction", direction)
			.param("status", status)
			.param("proration", proration)
			.param("t", ticket)
			.update();
	}

	/** Waits until some session is waiting on a row lock, so the commit happens after the read. */
	private void awaitBlockedOnALock() throws InterruptedException {
		for (int i = 0; i < 200; i++) {
			int waiting = jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
				.query(Integer.class)
				.single();
			if (waiting > 0) {
				return;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("the plan change request never waited on a lock");
	}

	private interface Call {

		HttpResponse<String> run() throws Exception;

	}

	private List<Integer> race(int threads, Call call) throws Exception {
		var calls = new ArrayList<Call>();
		for (int i = 0; i < threads; i++) {
			calls.add(call);
		}
		return race(threads, calls);
	}

	/** Starts every call at once and waits for all of them before reading any result. */
	private List<Integer> race(int threads, List<Call> calls) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			var start = new CountDownLatch(1);
			var futures = new ArrayList<Future<HttpResponse<String>>>();
			for (var call : calls) {
				futures.add(pool.submit(() -> {
					start.await();
					return call.run();
				}));
			}
			start.countDown();
			var statuses = new ArrayList<Integer>();
			for (var future : futures) {
				statuses.add(future.get().statusCode());
			}
			return statuses;
		}
		finally {
			pool.shutdownNow();
		}
	}

	private int planChanges(String subscriptionId) {
		return jdbc.sql("SELECT count(*) FROM plan_change WHERE subscription_id = :s")
			.param("s", UUID.fromString(subscriptionId))
			.query(Integer.class)
			.single();
	}

	private int ordersFor(String subscriptionId) {
		return jdbc.sql("SELECT count(*) FROM customer_order WHERE subscription_id = :s")
			.param("s", UUID.fromString(subscriptionId))
			.query(Integer.class)
			.single();
	}

	private String subscriptionPlan(String subscriptionId) {
		return jdbc.sql("SELECT p.code FROM subscription s JOIN plan p ON p.id = s.plan_id WHERE s.id = :id")
			.param("id", UUID.fromString(subscriptionId))
			.query(String.class)
			.single();
	}

	/** The stored status, not the EXPIRED that GET computes for an undecided row past its expiry. */
	private String approvalStatus(String approvalId) {
		return jdbc.sql("SELECT status FROM approval WHERE id = :id")
			.param("id", UUID.fromString(approvalId))
			.query(String.class)
			.single();
	}

	/** Key rows whose target is this id: an approval id, or a subscription id on the no-approval path. */
	private int keyRows(String approvalId) {
		return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE action = 'change_plan' AND target_id = :a")
			.param("a", approvalId)
			.query(Integer.class)
			.single();
	}

	private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
		return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}
}
