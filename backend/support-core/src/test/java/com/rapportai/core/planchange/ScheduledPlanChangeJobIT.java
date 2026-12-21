package com.rapportai.core.planchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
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
import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.plan.Plan;
import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.plan.PlanRepository;
import com.rapportai.core.planchange.ScheduledPlanChangeJob.Run;
import com.rapportai.core.subscription.Subscription;
import com.rapportai.core.subscription.SubscriptionRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;
import com.rapportai.core.testsupport.SettableClock;

/**
 * The job that applies SCHEDULED plan changes (a downgrade or same-price change waits for the period
 * end). Tests call runOnce() by hand; nothing runs it on a timer yet. The database is shared with
 * other test classes, so every assertion is about this test's own rows, and runs are drained until
 * nothing is left to apply.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ScheduledPlanChangeJobIT extends PostgresContainerSupport {

	@TestConfiguration
	static class FixedTime {

		@Bean
		@Primary
		SettableClock settableClock() {
			return new SettableClock();
		}
	}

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
	DataSource dataSource;

	@Autowired
	SettableClock clock;

	@Autowired
	ScheduledPlanChangeJob job;

	private final HttpClient http = HttpClient.newHttpClient();

	private Customer customer;

	private String basic; // 900 USD monthly

	private String pro; // 4900 USD monthly, every subscription's plan

	private String proPlus; // 4900 USD monthly, same price as pro

	private String team; // 9900 USD monthly

	private Plan proPlan;

	private String ticket;

	@BeforeEach
	void seed() {
		var run = UUID.randomUUID();
		customer = customers.save(new Customer("job-" + run + "@example.com", "Job Customer"));
		basic = plan("basic-" + run, "Basic", 900).getCode();
		proPlan = plan("pro-" + run, "Pro", 4900);
		pro = proPlan.getCode();
		proPlus = plan("pro-plus-" + run, "Pro Plus", 4900).getCode();
		team = plan("team-" + run, "Team", 9900).getCode();
		ticket = newTicket();
		clock.set(HALFWAY);
	}

	// --- 1. a due change is applied ---

	@ParameterizedTest
	@ValueSource(strings = { "downgrade", "samePrice" })
	void aDueChangeIsAppliedWithoutAChargeAndThePeriodStays(String kind) throws Exception {
		var target = kind.equals("downgrade") ? basic : proPlus;
		var sub = newSubscription(Subscription.Status.ACTIVE);
		var untouched = newSubscription(Subscription.Status.ACTIVE);
		var change = schedule(sub, target);
		clock.set(PERIOD_END);

		var run = drain();

		assertThat(run.applied()).containsOnlyOnce(change);
		assertThat(subscriptionPlan(sub)).isEqualTo(target);
		assertThat(changeStatus(change)).isEqualTo("APPLIED");
		assertThat(appliedAt(change)).isEqualTo(PERIOD_END);
		assertThat(skipReason(change)).isNull();
		assertThat(ordersFor(sub)).isZero(); // no money moves
		assertThat(periodEnd(sub)).isEqualTo(PERIOD_END); // billing is not this job's
		assertThat(subscriptionPlan(untouched)).isEqualTo(pro);
		assertThat(scheduledFor(sub)).isZero();
	}

	@Test
	void aTrialingSubscriptionIsChangedToo() throws Exception {
		var sub = newSubscription(Subscription.Status.TRIALING);
		var change = schedule(sub, basic);
		clock.set(PERIOD_END);

		assertThat(drain().applied()).contains(change);
		assertThat(subscriptionPlan(sub)).isEqualTo(basic);
	}

	// --- 2. due means effective_at <= now ---

	@Test
	void aChangeIsAppliedAtItsEffectiveTimeAndNotASecondBefore() throws Exception {
		var sub = newSubscription(Subscription.Status.ACTIVE);
		var change = schedule(sub, basic);

		clock.set(PERIOD_END.minusSeconds(1));
		var early = drain();

		assertThat(early.applied()).doesNotContain(change);
		assertThat(early.skipped()).doesNotContain(change);
		assertThat(changeStatus(change)).isEqualTo("SCHEDULED");
		assertThat(subscriptionPlan(sub)).isEqualTo(pro);

		clock.set(PERIOD_END);
		assertThat(drain().applied()).contains(change);
	}

	// --- 3. idempotent: the state change is the guard ---

	@Test
	void aSecondRunChangesNothing() throws Exception {
		var sub = newSubscription(Subscription.Status.ACTIVE);
		var change = schedule(sub, basic);
		clock.set(PERIOD_END);
		drain();

		clock.set(PERIOD_END.plusSeconds(3600));
		var second = drain();

		assertThat(second.applied()).doesNotContain(change);
		assertThat(second.skipped()).doesNotContain(change);
		assertThat(second.failed()).doesNotContain(change);
		assertThat(changeStatus(change)).isEqualTo("APPLIED");
		assertThat(appliedAt(change)).isEqualTo(PERIOD_END); // not rewritten
		assertThat(planChanges(sub)).isEqualTo(1);
		assertThat(subscriptionPlan(sub)).isEqualTo(basic);
	}

	// --- 4. a row another runner holds is skipped, not waited on ---

	@Test
	void aRowAnotherRunnerHoldsIsSkippedNotWaitedOn() throws Exception {
		var held = schedule(newSubscription(Subscription.Status.ACTIVE), basic);
		var heldSub = subscriptionOf(held);
		var free = schedule(newSubscription(Subscription.Status.ACTIVE), basic);
		clock.set(PERIOD_END);

		try (Connection other = dataSource.getConnection()) {
			other.setAutoCommit(false);
			try (var lock = other.prepareStatement("SELECT id FROM plan_change WHERE id = ? FOR UPDATE")) {
				lock.setObject(1, held);
				lock.executeQuery();
			}

			// Without SKIP LOCKED the run would wait on the held row until this connection ends.
			var run = CompletableFuture.supplyAsync(this::drain).get(10, TimeUnit.SECONDS);

			assertThat(run.applied()).contains(free).doesNotContain(held);
			assertThat(changeStatus(held)).isEqualTo("SCHEDULED");
			assertThat(subscriptionPlan(heldSub)).isEqualTo(pro);
			other.rollback();
		}

		assertThat(drain().applied()).contains(held);
		assertThat(subscriptionPlan(heldSub)).isEqualTo(basic);
	}

	// --- 5. two runs at once ---

	@Test
	void twoRunsAtOnceApplyEachChangeExactlyOnce() throws Exception {
		var ours = new ArrayList<UUID>();
		var subs = new ArrayList<String>();
		for (int i = 0; i < 20; i++) {
			var sub = newSubscription(Subscription.Status.ACTIVE);
			subs.add(sub);
			ours.add(schedule(sub, basic));
		}
		clock.set(PERIOD_END);

		var pool = Executors.newFixedThreadPool(2);
		var applied = new ArrayList<UUID>();
		try {
			var start = new CountDownLatch(1);
			var a = pool.submit(() -> {
				start.await();
				return job.runOnce();
			});
			var b = pool.submit(() -> {
				start.await();
				return job.runOnce();
			});
			start.countDown();
			applied.addAll(a.get(30, TimeUnit.SECONDS).applied());
			applied.addAll(b.get(30, TimeUnit.SECONDS).applied());
		}
		finally {
			pool.shutdownNow();
		}
		applied.addAll(drain().applied()); // anything left past a full batch

		for (var change : ours) {
			assertThat(Collections.frequency(applied, change)).as("times %s was applied", change).isEqualTo(1);
		}
		for (var sub : subs) {
			assertThat(subscriptionPlan(sub)).isEqualTo(basic);
		}
	}

	// --- 6, 7. a change that can no longer be applied is SKIPPED, not retried forever ---

	@ParameterizedTest
	@ValueSource(strings = { "CANCELED", "PAST_DUE" })
	void aChangeOnASubscriptionThatCanNoLongerChangeIsSkipped(String status) throws Exception {
		var sub = newSubscription(Subscription.Status.ACTIVE);
		var change = schedule(sub, basic);
		jdbc.sql("UPDATE subscription SET status = :status WHERE id = :id")
			.param("status", status)
			.param("id", UUID.fromString(sub))
			.update();
		clock.set(PERIOD_END);

		var run = drain();

		assertThat(run.skipped()).containsOnlyOnce(change);
		assertThat(run.applied()).doesNotContain(change);
		assertThat(changeStatus(change)).isEqualTo("SKIPPED");
		assertThat(skipReason(change)).isEqualTo("subscription_not_changeable");
		assertThat(appliedAt(change)).isNull();
		assertThat(subscriptionPlan(sub)).isEqualTo(pro);
		assertThat(scheduledFor(sub)).isZero(); // no longer due, and no longer blocks the subscription
	}

	@Test
	void aChangeWhoseFromPlanIsNoLongerTheSubscriptionsPlanIsSkipped() throws Exception {
		var sub = newSubscription(Subscription.Status.ACTIVE);
		var change = schedule(sub, basic);
		jdbc.sql("UPDATE subscription SET plan_id = (SELECT id FROM plan WHERE code = :team) WHERE id = :id")
			.param("team", team)
			.param("id", UUID.fromString(sub))
			.update();
		clock.set(PERIOD_END);

		var run = drain();

		assertThat(run.skipped()).containsOnlyOnce(change);
		assertThat(changeStatus(change)).isEqualTo("SKIPPED");
		assertThat(skipReason(change)).isEqualTo("plan_changed");
		assertThat(subscriptionPlan(sub)).isEqualTo(team); // left as it was
	}

	// --- 8. one failing row does not stop the others ---

	@Test
	void oneFailingChangeIsTriedOncePerRunAndDoesNotStopTheOthers() throws Exception {
		var brokenSub = newSubscription(Subscription.Status.ACTIVE);
		var broken = schedule(brokenSub, basic);
		var fine = schedule(newSubscription(Subscription.Status.ACTIVE), basic);
		var name = "fail_" + UUID.randomUUID().toString().replace("-", "");
		jdbc.sql("""
				CREATE FUNCTION %s() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN
				    IF NEW.id = '%s' THEN RAISE EXCEPTION 'test failure'; END IF;
				    RETURN NEW;
				END $$""".formatted(name, brokenSub)).update();
		jdbc.sql("CREATE TRIGGER %s BEFORE UPDATE ON subscription FOR EACH ROW EXECUTE FUNCTION %s()"
			.formatted(name, name)).update();
		List<Run> runs;
		try {
			clock.set(PERIOD_END);
			runs = drainRuns();
		}
		finally {
			jdbc.sql("DROP TRIGGER %s ON subscription".formatted(name)).update();
			jdbc.sql("DROP FUNCTION %s()".formatted(name)).update();
		}

		var all = merge(runs);
		assertThat(all.applied()).contains(fine);
		assertThat(all.failed()).contains(broken);
		for (var run : runs) { // remembered as failed for the rest of a run, never retried in it
			assertThat(Collections.frequency(run.failed(), broken)).isLessThanOrEqualTo(1);
		}
		assertThat(changeStatus(broken)).isEqualTo("SCHEDULED"); // its transaction rolled back
		assertThat(subscriptionPlan(brokenSub)).isEqualTo(pro);

		assertThat(drain().applied()).contains(broken); // a later run tries again
		assertThat(subscriptionPlan(brokenSub)).isEqualTo(basic);
	}

	// --- 9, 10. the API after the job ---

	@Test
	void replayingTheOriginalRequestAfterTheChangeAppliedReturnsTheStoredResponse() throws Exception {
		var sub = newSubscription(Subscription.Status.ACTIVE);
		var first = changeWithoutApproval(ticket, sub, basic);
		assertThat(first.statusCode()).isEqualTo(201);
		clock.set(PERIOD_END);
		drain();

		var replay = changeWithoutApproval(ticket, sub, basic);

		assertThat(replay.statusCode()).isEqualTo(201);
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(replay.body()).isEqualTo(first.body()); // history: it still says SCHEDULED
		assertThat(planChanges(sub)).isEqualTo(1);
		assertThat(subscriptionPlan(sub)).isEqualTo(basic);
	}

	@Test
	void aRequestAfterTheChangeAppliedIs409UntilThePeriodMovesThenStartsFromTheNewPlan() throws Exception {
		var sub = newSubscription(Subscription.Status.ACTIVE);
		schedule(sub, proPlus);
		clock.set(PERIOD_END);
		drain();

		// Nothing moves the period yet (no billing), so the subscription is past its period end.
		var ended = changeWithoutApproval(newTicket(), sub, basic);
		assertThat(ended.statusCode()).isEqualTo(409);
		assertThat(JsonPath.<String>read(ended.body(), "$.detail"))
			.isEqualTo("The subscription is not inside its current billing period.");

		// Once a period is current again, a change starts from the plan the job applied.
		jdbc.sql("UPDATE subscription SET current_period_end = :end WHERE id = :id")
			.param("end", OffsetDateTime.ofInstant(PERIOD_END.plusSeconds(28 * 86400), ZoneOffset.UTC))
			.param("id", UUID.fromString(sub))
			.update();
		var next = changeWithoutApproval(newTicket(), sub, basic);
		assertThat(next.statusCode()).isEqualTo(201);
		assertThat(JsonPath.<String>read(next.body(), "$.fromPlanCode")).isEqualTo(proPlus);
	}

	// --- 11. the schema backs the job's rules (V13) ---

	@Test
	void databaseRequiresAppliedAtExactlyOnAppliedRows() {
		var sub = newSubscription(Subscription.Status.ACTIVE);

		assertThatThrownBy(() -> insert(sub, basic, "DOWNGRADE", "SCHEDULED", 0, PERIOD_END, null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_applied_at_iff_applied");
		assertThatThrownBy(() -> insert(sub, team, "UPGRADE", "APPLIED", 0, null, null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_applied_at_iff_applied");
	}

	@Test
	void databaseAllowsAnAppliedDowngradeOnlyWithoutACharge() {
		var sub = newSubscription(Subscription.Status.ACTIVE);

		insert(sub, basic, "DOWNGRADE", "APPLIED", 0, PERIOD_END, null); // what the job leaves behind

		var other = newSubscription(Subscription.Status.ACTIVE);
		assertThatThrownBy(() -> insert(other, basic, "DOWNGRADE", "APPLIED", 100, PERIOD_END, null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_scheduled_has_no_charge");
	}

	@Test
	void databaseRequiresAKnownSkipReasonExactlyOnSkippedRows() {
		var sub = newSubscription(Subscription.Status.ACTIVE);

		assertThatThrownBy(() -> insert(sub, basic, "DOWNGRADE", "SKIPPED", 0, null, null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_skip_reason_iff_skipped");
		assertThatThrownBy(() -> insert(sub, basic, "DOWNGRADE", "SCHEDULED", 0, null, "plan_changed"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_skip_reason_iff_skipped");
		assertThatThrownBy(() -> insert(sub, basic, "DOWNGRADE", "SKIPPED", 0, null, "felt_like_it"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_skip_reason_known");
		assertThatThrownBy(() -> insert(sub, team, "UPGRADE", "SKIPPED", 0, null, "plan_changed"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_upgrade_iff_applied"); // an upgrade is only ever APPLIED
	}

	@Test
	void dueChangesHaveAPartialIndex() {
		var definition = jdbc.sql("SELECT indexdef FROM pg_indexes WHERE indexname = 'plan_change_due_idx'")
			.query(String.class)
			.single();

		assertThat(definition).contains("(effective_at)").contains("WHERE (status = 'SCHEDULED'::text)");
	}

	@Test
	void v13BackfillsAppliedAtOnRowsAppliedBeforeIt() throws Exception {
		// Migrate a scratch schema to V12, add an applied upgrade and a scheduled downgrade, then run V13.
		var schema = "backfill_" + UUID.randomUUID().toString().replace("-", "");
		try {
			flyway(schema, "12").migrate();
			try (Connection c = dataSource.getConnection(); var st = c.createStatement()) {
				st.execute("SET search_path = " + schema + ", public");
				st.execute("""
						INSERT INTO customer (id, email, name) VALUES ('00000000-0000-4000-8000-00000000c001',
						    'backfill@example.com', 'Backfill');
						INSERT INTO plan (id, code, name, price_cents, currency, billing_interval) VALUES
						    ('00000000-0000-4000-8000-00000000a001', 'pro', 'Pro', 4900, 'USD', 'MONTH'),
						    ('00000000-0000-4000-8000-00000000a002', 'team', 'Team', 9900, 'USD', 'MONTH'),
						    ('00000000-0000-4000-8000-00000000a003', 'basic', 'Basic', 900, 'USD', 'MONTH');
						INSERT INTO subscription (id, customer_id, plan_id, status, current_period_end) VALUES
						    ('00000000-0000-4000-8000-00000000b001', '00000000-0000-4000-8000-00000000c001',
						     '00000000-0000-4000-8000-00000000a002', 'ACTIVE', '2027-01-31T00:00:00Z'),
						    ('00000000-0000-4000-8000-00000000b002', '00000000-0000-4000-8000-00000000c001',
						     '00000000-0000-4000-8000-00000000a001', 'ACTIVE', '2027-01-31T00:00:00Z');
						INSERT INTO ticket (id, customer_id) VALUES ('T-BACKFILL', '00000000-0000-4000-8000-00000000c001');
						INSERT INTO plan_change (id, customer_id, subscription_id, from_plan_id, to_plan_id, direction,
						    status, effective_at, proration_cents, ticket_id) VALUES
						    ('00000000-0000-4000-8000-00000000d001', '00000000-0000-4000-8000-00000000c001',
						     '00000000-0000-4000-8000-00000000b001', '00000000-0000-4000-8000-00000000a001',
						     '00000000-0000-4000-8000-00000000a002', 'UPGRADE', 'APPLIED', '2027-01-15T12:00:00Z', 0,
						     'T-BACKFILL'),
						    ('00000000-0000-4000-8000-00000000d002', '00000000-0000-4000-8000-00000000c001',
						     '00000000-0000-4000-8000-00000000b002', '00000000-0000-4000-8000-00000000a001',
						     '00000000-0000-4000-8000-00000000a003', 'DOWNGRADE', 'SCHEDULED', '2027-01-31T00:00:00Z', 0,
						     'T-BACKFILL')""");
			}

			flyway(schema, "13").migrate();

			var rows = jdbc.sql("SELECT direction, applied_at FROM %s.plan_change ORDER BY id".formatted(schema))
				.query((rs, i) -> rs.getString(1) + "=" + rs.getObject(2, OffsetDateTime.class))
				.list();
			assertThat(rows).containsExactly("UPGRADE=2027-01-15T12:00Z", "DOWNGRADE=null");
		}
		finally {
			jdbc.sql("DROP SCHEMA IF EXISTS %s CASCADE".formatted(schema)).update();
		}
	}

	// --- helpers ---

	/** Runs until a run neither applies nor skips anything; other test classes' rows may be due too. */
	private Run drain() {
		return merge(drainRuns());
	}

	private List<Run> drainRuns() {
		var runs = new ArrayList<Run>();
		for (int i = 0; i < 50; i++) {
			var run = job.runOnce();
			runs.add(run);
			if (run.applied().isEmpty() && run.skipped().isEmpty()) {
				return runs;
			}
		}
		throw new AssertionError("the job never ran out of due changes");
	}

	private static Run merge(List<Run> runs) {
		var applied = new ArrayList<UUID>();
		var skipped = new ArrayList<UUID>();
		var failed = new ArrayList<UUID>();
		for (var run : runs) {
			applied.addAll(run.applied());
			skipped.addAll(run.skipped());
			failed.addAll(run.failed());
		}
		return new Run(applied, skipped, failed);
	}

	private Flyway flyway(String schema, String target) {
		return Flyway.configure()
			.dataSource(dataSource)
			.schemas(schema)
			.locations("classpath:db/migration")
			.target(target)
			.initSql("SET search_path = " + schema + ", public") // the vector type lives in public
			.load();
	}

	/** Scheduled through the API, as the agent does it, at HALFWAY; returns the plan-change id. */
	private UUID schedule(String sub, String planCode) throws Exception {
		var response = changeWithoutApproval(ticket, sub, planCode);
		assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("SCHEDULED");
		return UUID.fromString(JsonPath.read(response.body(), "$.planChangeId"));
	}

	private HttpResponse<String> changeWithoutApproval(String ticketId, String subscriptionId, String planCode)
			throws Exception {
		var json = "{\"ticketId\":\"" + ticketId + "\",\"subscriptionId\":\"" + subscriptionId
				+ "\",\"planCode\":\"" + planCode + "\"}";
		return http.send(HttpRequest.newBuilder(uri("/api/v1/me/plan-changes"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json))
			.build(), HttpResponse.BodyHandlers.ofString());
	}

	private void insert(String sub, String toPlan, String direction, String status, long proration,
			Instant appliedAt, String skipReason) {
		jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, ticket_id, applied_at, skip_reason)
				VALUES (:c, :s, (SELECT id FROM plan WHERE code = :from), (SELECT id FROM plan WHERE code = :to),
				    :direction, :status, :effective, :proration, :t, :applied, :reason)""")
			.param("c", customer.getId())
			.param("s", UUID.fromString(sub))
			.param("from", pro)
			.param("to", toPlan)
			.param("direction", direction)
			.param("status", status)
			.param("effective", OffsetDateTime.ofInstant(PERIOD_END, ZoneOffset.UTC))
			.param("proration", proration)
			.param("t", ticket)
			.param("applied", appliedAt == null ? null : OffsetDateTime.ofInstant(appliedAt, ZoneOffset.UTC))
			.param("reason", skipReason)
			.update();
	}

	private Plan plan(String code, String name, long cents) {
		return plans.save(new Plan(code, name, cents, "USD", BillingInterval.MONTH));
	}

	private String newSubscription(Subscription.Status status) {
		return subscriptions.save(new Subscription(customer, proPlan, status, PERIOD_END)).getId().toString();
	}

	private String newTicket() {
		var id = "T-" + UUID.randomUUID();
		jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
			.param("t", id)
			.param("c", customer.getId())
			.update();
		return id;
	}

	private String changeStatus(UUID change) {
		return column(change, "status", String.class);
	}

	private String skipReason(UUID change) {
		return jdbc.sql("SELECT skip_reason FROM plan_change WHERE id = :id")
			.param("id", change)
			.query((rs, i) -> rs.getString(1))
			.list()
			.get(0); // single() refuses a null value
	}

	private Instant appliedAt(UUID change) {
		return jdbc.sql("SELECT applied_at FROM plan_change WHERE id = :id")
			.param("id", change)
			.query((rs, i) -> {
				var value = rs.getObject(1, OffsetDateTime.class);
				return value == null ? null : value.toInstant();
			})
			.list()
			.get(0);
	}

	private String subscriptionOf(UUID change) {
		return column(change, "subscription_id", UUID.class).toString();
	}

	private <T> T column(UUID change, String name, Class<T> type) {
		return jdbc.sql("SELECT " + name + " FROM plan_change WHERE id = :id").param("id", change).query(type).single();
	}

	private int planChanges(String sub) {
		return count("SELECT count(*) FROM plan_change WHERE subscription_id = :s", sub);
	}

	private int scheduledFor(String sub) {
		return count("SELECT count(*) FROM plan_change WHERE subscription_id = :s AND status = 'SCHEDULED'", sub);
	}

	private int ordersFor(String sub) {
		return count("SELECT count(*) FROM customer_order WHERE subscription_id = :s", sub);
	}

	private int count(String sql, String sub) {
		return jdbc.sql(sql).param("s", UUID.fromString(sub)).query(Integer.class).single();
	}

	private Instant periodEnd(String sub) {
		return jdbc.sql("SELECT current_period_end FROM subscription WHERE id = :s")
			.param("s", UUID.fromString(sub))
			.query((rs, i) -> rs.getObject(1, OffsetDateTime.class).toInstant())
			.single();
	}

	private String subscriptionPlan(String sub) {
		return jdbc.sql("SELECT p.code FROM subscription s JOIN plan p ON p.id = s.plan_id WHERE s.id = :id")
			.param("id", UUID.fromString(sub))
			.query(String.class)
			.single();
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}
}
