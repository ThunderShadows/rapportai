package com.rapportai.core.me;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.jayway.jsonpath.JsonPath;
import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.order.CustomerOrder;
import com.rapportai.core.order.CustomerOrderRepository;
import com.rapportai.core.plan.Plan;
import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.plan.PlanRepository;
import com.rapportai.core.subscription.Subscription;
import com.rapportai.core.subscription.SubscriptionRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;

/**
 * The read actions over real HTTP. The caller proves it is agent-service with X-Service-Key and
 * names the session's customer with X-Customer-Id; every read is scoped to that customer.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReadActionsIT extends PostgresContainerSupport {

	@Autowired
	Environment env;

	@Autowired
	CustomerRepository customers;

	@Autowired
	PlanRepository plans;

	@Autowired
	SubscriptionRepository subscriptions;

	@Autowired
	CustomerOrderRepository orders;

	@Autowired
	JdbcClient jdbc;

	private final HttpClient http = HttpClient.newHttpClient();

	private Customer customerA;

	private Subscription subscriptionOfA;

	private CustomerOrder orderOfA;

	private Subscription subscriptionOfB;

	private CustomerOrder orderOfB;

	private Customer customerB;

	private Plan proPlan; // every subscription's plan

	private Plan basicPlan; // a cheaper target plan for pending changes

	private Instant periodEnd;

	@BeforeEach
	void seed() {
		// HTTP tests commit their data, so every run uses fresh unique values.
		var run = UUID.randomUUID();
		customerA = customers.save(new Customer("a-" + run + "@example.com", "Customer A"));
		var customerB = customers.save(new Customer("b-" + run + "@example.com", "Customer B"));
		var plan = plans.save(new Plan("pro-" + run, "Pro", 4900, "USD", BillingInterval.MONTH));
		var periodEnd = Instant.now().plus(30, ChronoUnit.DAYS);
		subscriptionOfA = subscriptions.save(new Subscription(customerA, plan, Subscription.Status.ACTIVE, periodEnd));
		subscriptionOfB = subscriptions.save(new Subscription(customerB, plan, Subscription.Status.ACTIVE, periodEnd));
		orderOfA = orders.save(new CustomerOrder(customerA, subscriptionOfA, 4900, "USD", CustomerOrder.Status.PAID));
		orderOfB = orders.save(new CustomerOrder(customerB, subscriptionOfB, 4900, "USD", CustomerOrder.Status.PAID));
		this.customerB = customerB;
		this.proPlan = plan;
		this.periodEnd = periodEnd;
		basicPlan = plans.save(new Plan("basic-" + run, "Basic", 900, "USD", BillingInterval.MONTH));
	}

	// --- get_customer ---

	@Test
	void getCustomerReturnsTheSessionCustomer() throws Exception {
		var response = getAs(customerA.getId(), "/api/v1/me/customer");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat((String) JsonPath.read(response.body(), "$.id")).isEqualTo(customerA.getId().toString());
		assertThat((String) JsonPath.read(response.body(), "$.email")).isEqualTo(customerA.getEmail());
	}

	@Test
	void getCustomerForUnknownSessionCustomerIs404() throws Exception {
		var response = getAs(UUID.randomUUID(), "/api/v1/me/customer");

		assertThat(response.statusCode()).isEqualTo(404);
	}

	// --- get_subscription ---

	@Test
	void listSubscriptionsReturnsOnlyTheSessionCustomers() throws Exception {
		var response = getAs(customerA.getId(), "/api/v1/me/subscriptions");

		assertThat(response.statusCode()).isEqualTo(200);
		List<String> ids = JsonPath.read(response.body(), "$[*].id");
		assertThat(ids).containsExactly(subscriptionOfA.getId().toString());
		assertThat((String) JsonPath.read(response.body(), "$[0].planCode")).startsWith("pro-");
	}

	@Test
	void getOwnSubscriptionIs200() throws Exception {
		var response = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + subscriptionOfA.getId());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat((String) JsonPath.read(response.body(), "$.status")).isEqualTo("ACTIVE");
	}

	@Test
	void getAnotherCustomersSubscriptionIs403ProblemJson() throws Exception {
		var response = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + subscriptionOfB.getId());

		assertThat(response.statusCode()).isEqualTo(403);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(response.body()).doesNotContain(subscriptionOfB.getCustomer().getId().toString());
	}

	@Test
	void getUnknownSubscriptionIs404() throws Exception {
		var response = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + UUID.randomUUID());

		assertThat(response.statusCode()).isEqualTo(404);
	}

	// --- get_subscription: a pending (SCHEDULED) plan change ---

	@Test
	void aSubscriptionWithoutAPlanChangeHasPendingPlanChangeNull() throws Exception {
		var response = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + subscriptionOfA.getId());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(JsonPath.<Object>read(response.body(), "$.pendingPlanChange")).isNull();
		assertThat(response.body()).contains("\"pendingPlanChange\":null"); // the key is there, as null
	}

	@Test
	void aScheduledDowngradeIsShownWithItsTargetPlanAndDate() throws Exception {
		var change = insertPlanChange(customerA, subscriptionOfA, "SCHEDULED", periodEnd);

		var response = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + subscriptionOfA.getId());

		assertThat(response.statusCode()).isEqualTo(200);
		var body = response.body();
		assertThat(JsonPath.<String>read(body, "$.pendingPlanChange.planChangeId")).isEqualTo(change.toString());
		assertThat(JsonPath.<String>read(body, "$.pendingPlanChange.toPlanCode")).isEqualTo(basicPlan.getCode());
		assertThat(JsonPath.<String>read(body, "$.pendingPlanChange.toPlanName")).isEqualTo("Basic");
		assertThat(JsonPath.<String>read(body, "$.pendingPlanChange.direction")).isEqualTo("DOWNGRADE");
		// The change takes effect at the period end (both stored to the microsecond by Postgres).
		assertThat(Instant.parse(JsonPath.read(body, "$.pendingPlanChange.effectiveAt")))
			.isEqualTo(Instant.parse(JsonPath.read(body, "$.currentPeriodEnd")));
		assertThat(JsonPath.<String>read(body, "$.planCode")).isEqualTo(proPlan.getCode()); // not changed yet
	}

	@Test
	void appliedOrSkippedChangesAreNotPending() throws Exception {
		insertPlanChange(customerA, subscriptionOfA, "APPLIED", periodEnd);
		insertPlanChange(customerA, subscriptionOfA, "SKIPPED", periodEnd);

		var one = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + subscriptionOfA.getId());
		var list = getAs(customerA.getId(), "/api/v1/me/subscriptions");

		assertThat(JsonPath.<Object>read(one.body(), "$.pendingPlanChange")).isNull();
		assertThat(JsonPath.<List<Object>>read(list.body(), "$[*].pendingPlanChange")).containsExactly((Object) null);
	}

	@Test
	void theListShowsEachSubscriptionsOwnPendingChange() throws Exception {
		var second = subscriptions.save(new Subscription(customerA, proPlan, Subscription.Status.ACTIVE, periodEnd));
		var change = insertPlanChange(customerA, second, "SCHEDULED", periodEnd);

		var response = getAs(customerA.getId(), "/api/v1/me/subscriptions");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(response.body(),
				"$[?(@.id == '" + second.getId() + "')].pendingPlanChange.planChangeId"))
			.containsExactly(change.toString());
		assertThat(JsonPath.<List<Object>>read(response.body(),
				"$[?(@.id == '" + subscriptionOfA.getId() + "')].pendingPlanChange"))
			.containsExactly((Object) null);
	}

	@Test
	void anotherCustomersPendingChangeNeverAppears() throws Exception {
		var theirs = insertPlanChange(customerB, subscriptionOfB, "SCHEDULED", periodEnd).toString();

		var list = getAs(customerA.getId(), "/api/v1/me/subscriptions");
		var own = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + subscriptionOfA.getId());
		var foreign = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + subscriptionOfB.getId());

		assertThat(list.body()).doesNotContain(theirs);
		assertThat(own.body()).doesNotContain(theirs);
		assertThat(foreign.statusCode()).isEqualTo(403);
		assertThat(foreign.body()).doesNotContain(theirs);
	}

	@Test
	void aDueChangeTheJobHasNotAppliedYetIsStillShown() throws Exception {
		var due = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);
		var change = insertPlanChange(customerA, subscriptionOfA, "SCHEDULED", due);

		var response = getAs(customerA.getId(), "/api/v1/me/subscriptions/" + subscriptionOfA.getId());

		assertThat(JsonPath.<String>read(response.body(), "$.pendingPlanChange.planChangeId"))
			.isEqualTo(change.toString());
		assertThat(Instant.parse(JsonPath.read(response.body(), "$.pendingPlanChange.effectiveAt"))).isEqualTo(due);
	}

	// --- get_orders ---

	@Test
	void listOrdersReturnsOnlyTheSessionCustomers() throws Exception {
		var response = getAs(customerA.getId(), "/api/v1/me/orders");

		assertThat(response.statusCode()).isEqualTo(200);
		List<String> ids = JsonPath.read(response.body(), "$[*].id");
		assertThat(ids).containsExactly(orderOfA.getId().toString());
		assertThat((Integer) JsonPath.read(response.body(), "$[0].amountCents")).isEqualTo(4900);
	}

	@Test
	void getAnotherCustomersOrderIs403() throws Exception {
		var response = getAs(customerA.getId(), "/api/v1/me/orders/" + orderOfB.getId());

		assertThat(response.statusCode()).isEqualTo(403);
	}

	// --- session checks ---

	@Test
	void missingServiceKeyIs401() throws Exception {
		var response = send(HttpRequest.newBuilder(uri("/api/v1/me/customer"))
			.header("X-Customer-Id", customerA.getId().toString()));

		assertThat(response.statusCode()).isEqualTo(401);
	}

	@Test
	void wrongServiceKeyIs401() throws Exception {
		var response = send(HttpRequest.newBuilder(uri("/api/v1/me/customer"))
			.header("X-Service-Key", "not-the-key")
			.header("X-Customer-Id", customerA.getId().toString()));

		assertThat(response.statusCode()).isEqualTo(401);
	}

	@Test
	void missingOrMalformedCustomerHeaderIs401() throws Exception {
		var missing = send(HttpRequest.newBuilder(uri("/api/v1/me/customer")).header("X-Service-Key", SERVICE_API_KEY));
		var malformed = send(HttpRequest.newBuilder(uri("/api/v1/me/customer"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", "not-a-uuid"));

		assertThat(missing.statusCode()).isEqualTo(401);
		assertThat(malformed.statusCode()).isEqualTo(401);
	}

	@Test
	void healthStaysOpenWithoutServiceKey() throws Exception {
		var response = send(HttpRequest.newBuilder(uri("/actuator/health")));

		assertThat(response.statusCode()).isEqualTo(200);
	}

	/** A downgrade from pro to basic, inserted directly (the job is off in tests, so nothing applies it). */
	private UUID insertPlanChange(Customer owner, Subscription subscription, String status, Instant effectiveAt) {
		var ticket = "T-" + UUID.randomUUID();
		jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
			.param("t", ticket)
			.param("c", owner.getId())
			.update();
		var effective = OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC);
		return jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, ticket_id, applied_at, skip_reason)
				VALUES (:c, :s, :from, :to, 'DOWNGRADE', :status, :effective, 0, :t, :applied, :reason)
				RETURNING id""")
			.param("c", owner.getId())
			.param("s", subscription.getId())
			.param("from", proPlan.getId())
			.param("to", basicPlan.getId())
			.param("status", status)
			.param("effective", effective)
			.param("t", ticket)
			.param("applied", status.equals("APPLIED") ? effective : null)
			.param("reason", status.equals("SKIPPED") ? "plan_changed" : null)
			.query(UUID.class)
			.single();
	}

	private HttpResponse<String> getAs(UUID customerId, String path) throws Exception {
		return send(HttpRequest.newBuilder(uri(path))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customerId.toString()));
	}

	private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
		return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}
}
