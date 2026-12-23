package com.rapportai.core.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataIntegrityViolationException;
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

import tools.jackson.databind.ObjectMapper;

/** request_approval over HTTP: POST and GET /api/v1/me/approvals, guarded by idempotency_keys. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApprovalWriteIT extends PostgresContainerSupport {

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

	@Autowired
	ObjectMapper mapper;

	@Autowired
	ApprovalWriteService approvals;

	private final HttpClient http = HttpClient.newHttpClient();

	private Customer customerA;

	private Customer customerB;

	private String ticketA;

	private String ticketB;

	private String orderA;

	private String orderA2;

	private String orderB;

	private String subscriptionA;

	private String subscriptionB;

	@BeforeEach
	void seed() {
		var run = UUID.randomUUID();
		customerA = customers.save(new Customer("a-" + run + "@example.com", "Customer A"));
		customerB = customers.save(new Customer("b-" + run + "@example.com", "Customer B"));
		var plan = plans.save(new Plan("pro-" + run, "Pro", 4900, "USD", BillingInterval.MONTH));
		var periodEnd = Instant.parse("2026-12-29T10:00:00Z");
		var subA = subscriptions.save(new Subscription(customerA, plan, Subscription.Status.ACTIVE, periodEnd));
		var subB = subscriptions.save(new Subscription(customerB, plan, Subscription.Status.ACTIVE, periodEnd));
		subscriptionA = subA.getId().toString();
		subscriptionB = subB.getId().toString();
		orderA = orders.save(new CustomerOrder(customerA, subA, 4900, "USD", CustomerOrder.Status.PAID))
			.getId()
			.toString();
		orderA2 = orders.save(new CustomerOrder(customerA, subA, 4900, "USD", CustomerOrder.Status.PAID))
			.getId()
			.toString();
		orderB = orders.save(new CustomerOrder(customerB, subB, 4900, "USD", CustomerOrder.Status.PAID))
			.getId()
			.toString();
		ticketA = "T-A-" + run;
		ticketB = "T-B-" + run;
		insertTicket(ticketA, customerA);
		insertTicket(ticketB, customerB);
	}

	// 1. First request: 201 PENDING with the params, a 72-hour expiry, one approval and one key row.
	@Test
	void firstRequestCreatesAPendingApproval() throws Exception {
		var response = post(customerA, refund(ticketA, orderA, orderA, 4900));

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(JsonPath.<String>read(response.body(), "$.approvalId")).isNotBlank();
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("PENDING");
		assertThat(JsonPath.<String>read(response.body(), "$.action")).isEqualTo("issue_refund");
		assertThat(JsonPath.<String>read(response.body(), "$.targetId")).isEqualTo(orderA);
		assertThat(JsonPath.<Integer>read(response.body(), "$.params.amountCents")).isEqualTo(4900);
		var created = Instant.parse(JsonPath.read(response.body(), "$.createdAt"));
		var expires = Instant.parse(JsonPath.read(response.body(), "$.expiresAt"));
		assertThat(Duration.between(created, expires)).isEqualTo(Duration.ofHours(72));
		assertThat(approvalsFor(customerA)).isEqualTo(1);
		assertThat(keyActionsFor(customerA)).containsExactly("request_approval");
	}

	// 1b. cancel_plan_change: the target is the customer's scheduled plan change, and the row stores the
	// hash the cancel will be checked against.
	@Test
	void aCancelPlanChangeApprovalIsCreatedForTheCustomersScheduledChange() throws Exception {
		var change = scheduledChange(customerA, ticketA, subscriptionA);

		var response = post(customerA, planChangeCancel(ticketA, change, change));

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(JsonPath.<String>read(response.body(), "$.action")).isEqualTo("cancel_plan_change");
		assertThat(JsonPath.<String>read(response.body(), "$.targetId")).isEqualTo(change);
		assertThat(JsonPath.<String>read(response.body(), "$.params.planChangeId")).isEqualTo(change);
		var stored = jdbc.sql("SELECT request_hash FROM approval WHERE ticket_id = :t")
			.param("t", ticketA)
			.query(byte[].class)
			.single();
		assertThat(stored).isEqualTo(approvals.planChangeCancelHash(ticketA, UUID.fromString(change)));
		assertThat(keyActionsFor(customerA)).containsExactly("request_approval");
	}

	// 2. Stored params are the same JSON value as the params sent (jsonb keeps no key order or spacing).
	@Test
	void storedParamsAreTheSameJsonValueAsTheParamsSent() throws Exception {
		var params = "{ \"amountCents\" : 4900,  \"orderId\" : \"" + orderA + "\" }";
		post(customerA, request(ticketA, "issue_refund", orderA, params));

		var stored = jdbc.sql("SELECT params::text FROM approval WHERE ticket_id = :t")
			.param("t", ticketA)
			.query(String.class)
			.single();

		assertThat(mapper.readTree(stored)).isEqualTo(mapper.readTree(params));
	}

	// 3. Replay: the same request again -> same 201 body plus the header, still one approval.
	@Test
	void replayReturnsTheSameApprovalAndTheReplayHeader() throws Exception {
		var body = refund(ticketA, orderA, orderA, 4900);

		var first = post(customerA, body);
		var second = post(customerA, body);

		assertThat(second.statusCode()).isEqualTo(201);
		assertThat(second.headers().firstValue("Idempotent-Replayed")).hasValue("true");
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(approvalsFor(customerA)).isEqualTo(1);
	}

	// 4. Reordered keys and different whitespace are the same request: replay, not 409.
	@Test
	void reorderedKeysAndWhitespaceReplay() throws Exception {
		var first = post(customerA, refund(ticketA, orderA, orderA, 4900));
		var reordered = """
				{
				  "policy": "duplicate-charge-policy",
				  "params": {   "amountCents": 4900, "orderId": "%s" },
				  "targetId": "%s", "action": "issue_refund",
				  "reason": "Second charge three minutes after the first.",   "ticketId": "%s"
				}""".formatted(orderA, orderA, ticketA);

		var second = post(customerA, reordered);

		assertThat(second.statusCode()).isEqualTo(201);
		assertThat(second.headers().firstValue("Idempotent-Replayed")).hasValue("true");
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(approvalsFor(customerA)).isEqualTo(1);
	}

	// 5. Same key, changed amount or plan: 409, nothing new stored, the first params stay.
	@Test
	void changedAmountOnTheSameOrderIsAConflict() throws Exception {
		post(customerA, refund(ticketA, orderA, orderA, 4900));

		var changed = post(customerA, refund(ticketA, orderA, orderA, 2500));

		assertThat(changed.statusCode()).isEqualTo(409);
		assertThat(changed.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(approvalsFor(customerA)).isEqualTo(1);
		assertThat(storedParam("amountCents")).isEqualTo("4900");
	}

	@Test
	void changedPlanOnTheSameSubscriptionIsAConflict() throws Exception {
		assertThat(post(customerA, planChange(ticketA, subscriptionA, subscriptionA, "team-monthly")).statusCode())
			.isEqualTo(201);

		var changed = post(customerA, planChange(ticketA, subscriptionA, subscriptionA, "basic-monthly"));

		assertThat(changed.statusCode()).isEqualTo(409);
		assertThat(approvalsFor(customerA)).isEqualTo(1);
		assertThat(storedParam("planCode")).isEqualTo("team-monthly");
	}

	// 6. A different order is a different target, so a different key: a second approval, not a 409.
	@Test
	void aDifferentOrderIsADifferentApproval() throws Exception {
		post(customerA, refund(ticketA, orderA, orderA, 4900));

		var other = post(customerA, refund(ticketA, orderA2, orderA2, 4900));

		assertThat(other.statusCode()).isEqualTo(201);
		assertThat(other.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(approvalsFor(customerA)).isEqualTo(2);
	}

	// 7. Anything that is not a valid refund or plan change: 422, and nothing is stored.
	@ParameterizedTest
	@ValueSource(strings = { "unknown-action", "cancel-subscription", "unknown-field", "float-amount",
			"string-amount", "zero-amount", "negative-amount", "huge-amount", "missing-amount", "missing-order",
			"order-not-a-uuid", "params-not-an-object", "missing-params", "plan-missing-code", "plan-blank-code",
			"plan-missing-subscription", "plan-unknown-field", "cancel-missing-id", "cancel-unknown-field",
			"cancel-not-a-uuid", "missing-reason", "missing-policy",
			"missing-ticket" })
	void invalidRequestsAre422(String variant) throws Exception {
		var body = switch (variant) {
			case "unknown-action" -> request(ticketA, "made_up", orderA, refundParams(orderA, "4900"));
			case "cancel-subscription" ->
				request(ticketA, "cancel_subscription", subscriptionA, "{\"subscriptionId\":\"" + subscriptionA + "\"}");
			case "unknown-field" -> request(ticketA, "issue_refund", orderA,
					"{\"orderId\":\"" + orderA + "\",\"amountCents\":4900,\"currency\":\"USD\"}");
			case "float-amount" -> request(ticketA, "issue_refund", orderA, refundParams(orderA, "4900.0"));
			case "string-amount" -> request(ticketA, "issue_refund", orderA, refundParams(orderA, "\"4900\""));
			case "zero-amount" -> request(ticketA, "issue_refund", orderA, refundParams(orderA, "0"));
			case "negative-amount" -> request(ticketA, "issue_refund", orderA, refundParams(orderA, "-100"));
			case "huge-amount" -> request(ticketA, "issue_refund", orderA, refundParams(orderA, "99999999999999999999"));
			case "missing-amount" -> request(ticketA, "issue_refund", orderA, "{\"orderId\":\"" + orderA + "\"}");
			case "missing-order" -> request(ticketA, "issue_refund", orderA, "{\"amountCents\":4900}");
			case "order-not-a-uuid" -> request(ticketA, "issue_refund", "order-1", refundParams("order-1", "4900"));
			case "params-not-an-object" -> request(ticketA, "issue_refund", orderA, "[4900]");
			case "missing-params" -> "{\"ticketId\":\"" + ticketA + "\",\"action\":\"issue_refund\",\"targetId\":\""
					+ orderA + "\",\"reason\":\"r\",\"policy\":\"refund-policy\"}";
			case "plan-missing-code" ->
				request(ticketA, "change_plan", subscriptionA, "{\"subscriptionId\":\"" + subscriptionA + "\"}");
			case "plan-blank-code" -> request(ticketA, "change_plan", subscriptionA,
					"{\"subscriptionId\":\"" + subscriptionA + "\",\"planCode\":\" \"}");
			case "plan-missing-subscription" ->
				request(ticketA, "change_plan", subscriptionA, "{\"planCode\":\"team-monthly\"}");
			case "plan-unknown-field" -> request(ticketA, "change_plan", subscriptionA, "{\"subscriptionId\":\""
					+ subscriptionA + "\",\"planCode\":\"team-monthly\",\"direction\":\"downgrade\"}");
			case "cancel-missing-id" -> request(ticketA, "cancel_plan_change", subscriptionA, "{}");
			case "cancel-unknown-field" -> request(ticketA, "cancel_plan_change", subscriptionA,
					"{\"planChangeId\":\"" + subscriptionA + "\",\"subscriptionId\":\"" + subscriptionA + "\"}");
			case "cancel-not-a-uuid" -> planChangeCancel(ticketA, "change-1", "change-1");
			case "missing-reason" -> refund(ticketA, orderA, orderA, 4900).replace(
					"\"reason\":\"Second charge three minutes after the first.\",", "");
			case "missing-policy" -> refund(ticketA, orderA, orderA, 4900).replace(
					",\"policy\":\"duplicate-charge-policy\"", "");
			default -> refund(ticketA, orderA, orderA, 4900).replace("\"ticketId\":\"" + ticketA + "\",", "");
		};

		var response = post(customerA, body);

		assertThat(response.statusCode()).as(variant).isEqualTo(422);
		assertThat(approvalsFor(customerA)).isZero();
		assertThat(keyActionsFor(customerA)).isEmpty();
	}

	// 8. The target must be the order or subscription named in params.
	@Test
	void targetThatDiffersFromTheParamsIs422() throws Exception {
		var refund = post(customerA, refund(ticketA, orderA2, orderA, 4900));
		var plan = post(customerA, planChange(ticketA, orderA, subscriptionA, "team-monthly"));
		var change = scheduledChange(customerA, ticketA, subscriptionA);
		var cancel = post(customerA, planChangeCancel(ticketA, subscriptionA, change));

		assertThat(refund.statusCode()).isEqualTo(422);
		assertThat(plan.statusCode()).isEqualTo(422);
		assertThat(cancel.statusCode()).isEqualTo(422);
		assertThat(approvalsFor(customerA)).isZero();
		assertThat(keyActionsFor(customerA)).isEmpty();
	}

	// 9. Tickets, orders and subscriptions must be the session customer's: otherwise the same 404.
	@ParameterizedTest
	@ValueSource(strings = { "unknown-ticket", "foreign-ticket", "foreign-order", "unknown-order",
			"foreign-subscription", "foreign-plan-change", "unknown-plan-change" })
	void anythingNotTheCustomersIs404(String variant) throws Exception {
		var unknown = UUID.randomUUID().toString();
		var body = switch (variant) {
			case "foreign-plan-change" -> {
				var foreign = scheduledChange(customerB, ticketB, subscriptionB);
				yield planChangeCancel(ticketA, foreign, foreign);
			}
			case "unknown-plan-change" -> planChangeCancel(ticketA, unknown, unknown);
			case "unknown-ticket" -> refund("T-unknown", orderA, orderA, 4900);
			case "foreign-ticket" -> refund(ticketB, orderA, orderA, 4900);
			case "foreign-order" -> refund(ticketA, orderB, orderB, 4900);
			case "unknown-order" -> refund(ticketA, unknown, unknown, 4900);
			default -> planChange(ticketA, subscriptionB, subscriptionB, "team-monthly");
		};

		var response = post(customerA, body);

		assertThat(response.statusCode()).as(variant).isEqualTo(404);
		assertThat(approvalsFor(customerA)).isZero();
		assertThat(keyActionsFor(customerA)).isEmpty();
	}

	// 10. Concurrent identical requests: one approval, one id.
	@Test
	void concurrentIdenticalRequestsCreateExactlyOneApproval() throws Exception {
		int threads = 8; // below the connection pool size (10), so each request has a connection
		var body = refund(ticketA, orderA, orderA, 4900);
		var start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<HttpResponse<String>>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				futures.add(pool.submit(() -> {
					start.await();
					return post(customerA, body);
				}));
			}
			start.countDown();
			var ids = new HashSet<String>();
			for (var future : futures) {
				var response = future.get();
				assertThat(response.statusCode()).isEqualTo(201);
				ids.add(JsonPath.read(response.body(), "$.approvalId"));
			}

			assertThat(ids).hasSize(1);
			assertThat(approvalsFor(customerA)).isEqualTo(1);
		}
		finally {
			pool.shutdownNow();
		}
	}

	// 11. GET returns the current row to its customer; anyone else, or an unknown id, gets 404.
	@Test
	void getReturnsTheApprovalOnlyToItsCustomer() throws Exception {
		var created = post(customerA, planChange(ticketA, subscriptionA, subscriptionA, "team-monthly"));
		String id = JsonPath.read(created.body(), "$.approvalId");

		var own = get(customerA, id);
		var foreign = get(customerB, id);
		var unknown = get(customerA, UUID.randomUUID().toString());

		assertThat(own.statusCode()).isEqualTo(200);
		assertThat(JsonPath.<String>read(own.body(), "$.status")).isEqualTo("PENDING");
		assertThat(JsonPath.<String>read(own.body(), "$.params.planCode")).isEqualTo("team-monthly");
		assertThat(JsonPath.<String>read(own.body(), "$.policy")).isEqualTo("plan-change-policy");
		assertThat(foreign.statusCode()).isEqualTo(404);
		assertThat(foreign.body()).doesNotContain("team-monthly");
		assertThat(unknown.statusCode()).isEqualTo(404);
	}

	// 12. The request hash on the row is the hash the key row stored for the same request.
	@Test
	void approvalStoresTheRequestHash() throws Exception {
		post(customerA, refund(ticketA, orderA, orderA, 4900));

		var hashes = jdbc.sql("""
				SELECT a.request_hash = k.request_hash FROM approval a
				JOIN idempotency_keys k ON k.customer_id = a.customer_id AND k.ticket_id = a.ticket_id
				 AND k.action = 'request_approval' AND k.target_id = a.target_id
				WHERE a.ticket_id = :t""").param("t", ticketA).query(Boolean.class).single();

		assertThat(hashes).isTrue();
	}

	// 13. One open (PENDING or APPROVED) approval per customer, ticket, action and target. A PENDING row
	// past expires_at still counts as open until something marks it EXPIRED.
	@Test
	void databaseAllowsOneOpenApprovalPerTarget() {
		insertDirectly("PENDING", "now() + interval '72 hours'");
		assertThatThrownBy(() -> insertDirectly("PENDING", "now() + interval '72 hours'"))
			.isInstanceOf(DataIntegrityViolationException.class);

		setStatuses("APPROVED");
		assertThatThrownBy(() -> insertDirectly("PENDING", "now() + interval '72 hours'"))
			.isInstanceOf(DataIntegrityViolationException.class);

		for (String closed : List.of("REJECTED", "EXPIRED", "EXECUTED")) {
			setStatuses(closed);
			insertDirectly("PENDING", "now() + interval '72 hours'"); // closed rows don't block
			setStatuses(closed);
		}
	}

	// 14. An open approval written by another path (no key row) blocks a new one: 409, not 500.
	@Test
	void hittingTheOneOpenApprovalIndexIsA409() throws Exception {
		insertDirectly("PENDING", "now() + interval '72 hours'");

		var response = post(customerA, refund(ticketA, orderA, orderA, 4900));

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(approvalsFor(customerA)).isEqualTo(1);
		assertThat(keyActionsFor(customerA)).isEmpty(); // the key row rolled back with the insert
	}

	@Test
	void anExpiredButUnmarkedPendingApprovalStillBlocks() {
		insertDirectly("PENDING", "now() + interval '72 hours'");
		jdbc.sql("UPDATE approval SET created_at = now() - interval '4 days', expires_at = now() - interval '1 day' "
				+ "WHERE ticket_id = :t").param("t", ticketA).update();

		assertThatThrownBy(() -> insertDirectly("PENDING", "now() + interval '72 hours'"))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseRejectsAnUnknownStatusAndAForeignTicket() {
		assertThatThrownBy(() -> insertDirectly("MADE_UP", "now() + interval '72 hours'"))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> jdbc.sql(insertSql())
			.param("c", customerB.getId())
			.param("t", ticketA)
			.param("target", orderA)
			.param("status", "PENDING")
			.update()).isInstanceOf(DataIntegrityViolationException.class);
	}

	// --- helpers ---

	private String refund(String ticket, String target, String orderId, long amountCents) {
		return request(ticket, "issue_refund", target, refundParams(orderId, String.valueOf(amountCents)))
			.replace("\"refund-policy\"", "\"duplicate-charge-policy\"");
	}

	private static String refundParams(String orderId, String amountJson) {
		return "{\"orderId\":\"" + orderId + "\",\"amountCents\":" + amountJson + "}";
	}

	private String planChange(String ticket, String target, String subscriptionId, String planCode) {
		return request(ticket, "change_plan", target,
				"{\"subscriptionId\":\"" + subscriptionId + "\",\"planCode\":\"" + planCode + "\"}")
			.replace("\"refund-policy\"", "\"plan-change-policy\"");
	}

	private String planChangeCancel(String ticket, String target, String planChangeId) {
		return request(ticket, "cancel_plan_change", target, "{\"planChangeId\":\"" + planChangeId + "\"}")
			.replace("\"refund-policy\"", "\"plan-change-policy\"");
	}

	/** A SCHEDULED downgrade on the subscription, written straight to the table; returns its id. */
	private String scheduledChange(Customer customer, String ticket, String subscriptionId) {
		var basic = plans.save(new Plan("basic-" + UUID.randomUUID(), "Basic", 900, "USD", BillingInterval.MONTH));
		return jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, ticket_id)
				SELECT :c, s.id, s.plan_id, :to, 'DOWNGRADE', 'SCHEDULED', s.current_period_end, 0, :t
				FROM subscription s WHERE s.id = :s
				RETURNING id""")
			.param("c", customer.getId())
			.param("s", UUID.fromString(subscriptionId))
			.param("to", basic.getId())
			.param("t", ticket)
			.query(String.class)
			.single();
	}

	private static String request(String ticket, String action, String target, String paramsJson) {
		return "{\"ticketId\":\"" + ticket + "\",\"action\":\"" + action + "\",\"targetId\":\"" + target
				+ "\",\"params\":" + paramsJson
				+ ",\"reason\":\"Second charge three minutes after the first.\",\"policy\":\"refund-policy\"}";
	}

	private void insertTicket(String ticket, Customer customer) {
		jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
			.param("t", ticket)
			.param("c", customer.getId())
			.update();
	}

	private static String insertSql() {
		return """
				INSERT INTO approval (customer_id, ticket_id, action, target_id, params, request_hash, status,
				                      reason, policy, expires_at)
				VALUES (:c, :t, 'issue_refund', :target, '{}'::jsonb, sha256('x'::bytea), :status,
				        'r', 'refund-policy', now() + interval '72 hours')""";
	}

	private void insertDirectly(String status, String expiresAtSql) {
		jdbc.sql(insertSql().replace("now() + interval '72 hours'", expiresAtSql))
			.param("c", customerA.getId())
			.param("t", ticketA)
			.param("target", orderA)
			.param("status", status)
			.update();
	}

	private void setStatuses(String status) {
		boolean decided = List.of("APPROVED", "REJECTED", "EXECUTED").contains(status);
		jdbc.sql("UPDATE approval SET status = :s, decided_by = :by, decided_at = :at WHERE ticket_id = :t")
			.param("s", status)
			.param("by", decided ? "approver-1" : null)
			.param("at", decided ? java.time.OffsetDateTime.now() : null)
			.param("t", ticketA)
			.update();
	}

	private long approvalsFor(Customer customer) {
		return jdbc.sql("SELECT count(*) FROM approval WHERE customer_id = :c")
			.param("c", customer.getId())
			.query(Long.class)
			.single();
	}

	private List<String> keyActionsFor(Customer customer) {
		return jdbc.sql("SELECT action FROM idempotency_keys WHERE customer_id = :c")
			.param("c", customer.getId())
			.query(String.class)
			.list();
	}

	private String storedParam(String name) {
		return jdbc.sql("SELECT params ->> :n FROM approval WHERE ticket_id = :t")
			.param("n", name)
			.param("t", ticketA)
			.query(String.class)
			.single();
	}

	private HttpResponse<String> post(Customer customer, String json) throws Exception {
		return http.send(HttpRequest.newBuilder(uri("/api/v1/me/approvals"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json))
			.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> get(Customer customer, String id) throws Exception {
		return http.send(HttpRequest.newBuilder(uri("/api/v1/me/approvals/" + id))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.GET()
			.build(), HttpResponse.BodyHandlers.ofString());
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}
}
