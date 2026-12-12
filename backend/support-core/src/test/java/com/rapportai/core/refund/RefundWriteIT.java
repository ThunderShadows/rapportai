package com.rapportai.core.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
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
import org.springframework.core.env.Environment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.jayway.jsonpath.JsonPath;
import com.rapportai.core.approval.ApprovalWriteService;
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
 * issue_refund: POST /api/v1/me/refunds carries out an APPROVED approval exactly once. Key = ticket +
 * issue_refund + approval id. Locks are taken approval first, then order.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RefundWriteIT extends PostgresContainerSupport {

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
	ApprovalWriteService approvalService;

	@Autowired
	DataSource dataSource;

	private final HttpClient http = HttpClient.newHttpClient();

	private Customer customer;

	private Customer other;

	private Subscription subscription;

	private String order; // 4900 cents, PAID

	private String ticket;

	@BeforeEach
	void seed() {
		var run = UUID.randomUUID();
		customer = customers.save(new Customer("a-" + run + "@example.com", "Customer A"));
		other = customers.save(new Customer("b-" + run + "@example.com", "Customer B"));
		var plan = plans.save(new Plan("pro-" + run, "Pro", 4900, "USD", BillingInterval.MONTH));
		subscription = subscriptions.save(
				new Subscription(customer, plan, Subscription.Status.ACTIVE, Instant.parse("2026-12-29T10:00:00Z")));
		order = newOrder(customer, 4900);
		ticket = newTicket(customer);
	}

	// --- the first call ---

	@Test
	void approvedRefundIsCarriedOutOnce() throws Exception {
		var approval = approved(ticket, order, 4900);

		var response = refund(ticket, approval, order, "4900");

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(JsonPath.<String>read(response.body(), "$.refundId")).isNotBlank();
		assertThat(JsonPath.<String>read(response.body(), "$.ticketId")).isEqualTo(ticket);
		assertThat(JsonPath.<String>read(response.body(), "$.approvalId")).isEqualTo(approval);
		assertThat(JsonPath.<String>read(response.body(), "$.orderId")).isEqualTo(order);
		assertThat(JsonPath.<Integer>read(response.body(), "$.amountCents")).isEqualTo(4900);
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("SUCCEEDED");
		assertThat(JsonPath.<String>read(response.body(), "$.createdAt")).isNotBlank();
		assertThat(refundsFor(order)).isEqualTo(1);
		assertThat(jdbc.sql("SELECT ticket_id || '|' || approval_id || '|' || amount_cents || '|' || status "
				+ "FROM refund WHERE order_id = :o").param("o", UUID.fromString(order)).query(String.class).single())
			.isEqualTo(ticket + "|" + approval + "|4900|SUCCEEDED");
		assertThat(orderStatus(order)).isEqualTo("REFUNDED");
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");
		assertThat(keyRows(approval)).isEqualTo(1);
	}

	@Test
	void partialThenFullRefundMovesTheOrderToPartiallyThenFullyRefunded() throws Exception {
		var first = approved(ticket, order, 1900);
		assertThat(refund(ticket, first, order, "1900").statusCode()).isEqualTo(201);
		assertThat(orderStatus(order)).isEqualTo("PARTIALLY_REFUNDED");

		var secondTicket = newTicket(customer);
		var second = approved(secondTicket, order, 3000);
		assertThat(refund(secondTicket, second, order, "3000").statusCode()).isEqualTo(201);

		assertThat(orderStatus(order)).isEqualTo("REFUNDED");
		assertThat(refundsFor(order)).isEqualTo(2);
	}

	// --- replays: the backend changes exactly once ---

	@Test
	void sameRequestTwiceRefundsOnceAndReplaysTheStoredResponse() throws Exception {
		var approval = approved(ticket, order, 4900);

		var first = refund(ticket, approval, order, "4900");
		var second = refund(ticket, approval, order, "4900");

		assertThat(second.statusCode()).isEqualTo(201);
		assertThat(second.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(refundsFor(order)).isEqualTo(1);
	}

	@Test
	void replayAfterTheApprovalIsExecutedReturnsTheStored201NotA409() throws Exception {
		var approval = approved(ticket, order, 4900);
		var first = refund(ticket, approval, order, "4900");
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");

		var replay = refund(ticket, approval, order, "4900");

		assertThat(replay.statusCode()).isEqualTo(201);
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(replay.body()).isEqualTo(first.body());
	}

	@Test
	void concurrentDuplicatesRefundExactlyOnce() throws Exception {
		var approval = approved(ticket, order, 4900);

		var statuses = race(8, () -> refund(ticket, approval, order, "4900"));

		assertThat(statuses).containsOnly(201);
		assertThat(refundsFor(order)).isEqualTo(1);
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");
	}

	// --- the same approval with a different body is refused by the key ---

	@ParameterizedTest
	@ValueSource(strings = { "amount", "order" })
	void sameApprovalWithADifferentBodyIsRefusedByTheKey(String changed) throws Exception {
		var approval = approved(ticket, order, 4900);
		var first = refund(ticket, approval, order, "4900");
		assertThat(first.statusCode()).isEqualTo(201);
		var otherOrder = newOrder(customer, 4900);

		var response = changed.equals("amount") ? refund(ticket, approval, order, "100")
				: refund(ticket, approval, otherOrder, "4900");

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(response.body()).contains("Idempotency key reused");
		assertThat(refundsFor(order)).isEqualTo(1);
		assertThat(refundsFor(otherOrder)).isZero();
		assertThat(approvalStatus(approval)).isEqualTo("EXECUTED");
		assertThat(keyRows(approval)).isEqualTo(1);
	}

	// --- the request must be exactly what was approved ---

	@ParameterizedTest
	@ValueSource(strings = { "amount", "order" })
	void requestThatDiffersFromTheApprovalIs409AndStoresNothing(String changed) throws Exception {
		var approval = approved(ticket, order, 4900);
		var otherOrder = newOrder(customer, 4900);

		var response = changed.equals("amount") ? refund(ticket, approval, order, "4800")
				: refund(ticket, approval, otherOrder, "4900");

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(refundsFor(order) + refundsFor(otherOrder)).isZero();
		assertThat(approvalStatus(approval)).isEqualTo("APPROVED");
		assertThat(keyRows(approval)).isZero(); // rolled back, so the right request can still run
		assertThat(refund(ticket, approval, order, "4900").statusCode()).isEqualTo(201);
	}

	// --- only an APPROVED approval inside its expiry can be carried out ---

	@ParameterizedTest
	@ValueSource(strings = { "PENDING", "REJECTED", "EXECUTED", "APPROVED_PAST_EXPIRY", "PENDING_PAST_EXPIRY" })
	void approvalThatCannotBeCarriedOutIs409AndChangesNothing(String state) throws Exception {
		var approval = requested(ticket, order, 4900);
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

		var response = refund(ticket, approval, order, "4900");

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(response.headers().firstValue("Content-Type"))
			.hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(refundsFor(order)).isZero();
		assertThat(approvalStatus(approval)).isEqualTo(before);
		assertThat(keyRows(approval)).isZero();
		assertThat(orderStatus(order)).isEqualTo("PAID");
	}

	// --- money rules support-core enforces whatever was approved ---

	@Test
	void refundBeyondWhatIsLeftOnTheOrderIs409() throws Exception {
		var first = approved(ticket, order, 3000);
		assertThat(refund(ticket, first, order, "3000").statusCode()).isEqualTo(201);
		var secondTicket = newTicket(customer);
		var second = approved(secondTicket, order, 2000); // only 1900 left

		var response = refund(secondTicket, second, order, "2000");

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(refundsFor(order)).isEqualTo(1);
		assertThat(approvalStatus(second)).isEqualTo("APPROVED");
		assertThat(keyRows(second)).isZero();
		assertThat(orderStatus(order)).isEqualTo("PARTIALLY_REFUNDED");
	}

	@ParameterizedTest
	@ValueSource(strings = { "REFUNDED", "FAILED" })
	void orderThatIsNotRefundableIs409(String status) throws Exception {
		var approval = approved(ticket, order, 4900);
		jdbc.sql("UPDATE customer_order SET status = :s WHERE id = :id")
			.param("s", status)
			.param("id", UUID.fromString(order))
			.update();

		var response = refund(ticket, approval, order, "4900");

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(refundsFor(order)).isZero();
		assertThat(approvalStatus(approval)).isEqualTo("APPROVED");
		assertThat(keyRows(approval)).isZero();
		assertThat(orderStatus(order)).isEqualTo(status);
	}

	/**
	 * Different approvals (so different keys) for the same order, each 3000 against a 4900 charge, all
	 * at once: only the order lock stops two of them reading "nothing refunded yet". Four contenders
	 * so the reads overlap on every run, not just most runs.
	 */
	@Test
	void approvalsForTheSameOrderRacingOverTheChargeOnlyOneSucceeds() throws Exception {
		var approvals = new ArrayList<String>();
		var calls = new ArrayList<Call>();
		for (int i = 0; i < 4; i++) {
			var t = i == 0 ? ticket : newTicket(customer);
			var a = approved(t, order, 3000);
			approvals.add(a);
			calls.add(() -> refund(t, a, order, "3000"));
		}

		var statuses = race(calls.size(), calls);

		assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409, 409);
		assertThat(refundsFor(order)).isEqualTo(1);
		assertThat(jdbc.sql("SELECT sum(amount_cents) FROM refund WHERE order_id = :o")
			.param("o", UUID.fromString(order))
			.query(Long.class)
			.single()).isEqualTo(3000L);
		assertThat(approvals.stream().mapToInt(this::keyRows).sum()).isEqualTo(1);
		assertThat(approvals.stream().map(this::approvalStatus).toList())
			.containsExactlyInAnyOrder("EXECUTED", "APPROVED", "APPROVED", "APPROVED");
		assertThat(orderStatus(order)).isEqualTo("PARTIALLY_REFUNDED");
	}

	/**
	 * Deterministic version of the race: the test holds the order lock with an uncommitted 3000 refund,
	 * the request must wait for it and then see it. Without FOR UPDATE on the order the request reads
	 * "nothing refunded yet" and over-refunds on every run.
	 */
	@Test
	void refundWaitsForTheOrderLockAndSeesTheCommittedRefund() throws Exception {
		var approval = approved(ticket, order, 3000);
		try (var holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			try (var lock = holder.prepareStatement("SELECT 1 FROM customer_order WHERE id = ? FOR UPDATE");
					var insert = holder.prepareStatement("INSERT INTO refund (customer_id, order_id, amount_cents, "
							+ "reason, status) VALUES (?, ?, 3000, 'other refund', 'SUCCEEDED')")) {
				lock.setObject(1, UUID.fromString(order));
				lock.executeQuery().close();
				insert.setObject(1, customer.getId());
				insert.setObject(2, UUID.fromString(order));
				insert.executeUpdate();
			}
			ExecutorService pool = Executors.newSingleThreadExecutor();
			try {
				var pending = pool.submit(() -> refund(ticket, approval, order, "3000"));
				awaitBlockedOnALock();
				holder.commit();

				var response = pending.get();
				assertThat(response.statusCode()).isEqualTo(409);
			}
			finally {
				pool.shutdownNow();
			}
		}
		assertThat(jdbc.sql("SELECT sum(amount_cents) FROM refund WHERE order_id = :o")
			.param("o", UUID.fromString(order))
			.query(Long.class)
			.single()).isEqualTo(3000L);
		assertThat(approvalStatus(approval)).isEqualTo("APPROVED");
		assertThat(keyRows(approval)).isZero();
	}

	// --- tenant boundary: missing and another customer's look the same ---

	@Test
	void anotherCustomersApprovalIs404() throws Exception {
		var approval = approved(ticket, order, 4900);
		var theirTicket = newTicket(other);
		var theirOrder = newOrder(other, 4900);

		var response = refundAs(other, theirTicket, approval, theirOrder, "4900");

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(approvalStatus(approval)).isEqualTo("APPROVED");
	}

	@Test
	void anotherCustomersTicketIs404() throws Exception {
		var approval = approved(ticket, order, 4900);

		var response = refundAs(other, ticket, approval, order, "4900");

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(refundsFor(order)).isZero();
	}

	@Test
	void anotherCustomersOrderIs404() throws Exception {
		var approval = approved(ticket, order, 4900);
		var theirOrder = newOrder(other, 4900);

		var response = refund(ticket, approval, theirOrder, "4900");

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(refundsFor(theirOrder)).isZero();
	}

	@Test
	void approvalOfAnotherTicketIs404() throws Exception {
		var approval = approved(ticket, order, 4900);
		var otherTicket = newTicket(customer);

		var response = refund(otherTicket, approval, order, "4900");

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(approvalStatus(approval)).isEqualTo("APPROVED");
		assertThat(refundsFor(order)).isZero();
		assertThat(keyRows(approval)).isZero(); // the 404 inside the key rolled the key row back
	}

	@Test
	void unknownApprovalIs404() throws Exception {
		var response = refund(ticket, UUID.randomUUID().toString(), order, "4900");

		assertThat(response.statusCode()).isEqualTo(404);
	}

	// --- shape: 422, nothing stored ---

	@ParameterizedTest
	@ValueSource(strings = { "noApproval", "noAmount", "zero", "negative", "float", "string", "stringHundred",
			"hundredPointZero", "exponent", "aboveLongMax" })
	void invalidBodyIs422(String variant) throws Exception {
		var approval = approved(ticket, order, 4900);
		var json = switch (variant) {
			case "noApproval" -> "{\"ticketId\":\"" + ticket + "\",\"orderId\":\"" + order + "\",\"amountCents\":4900}";
			case "noAmount" -> body(ticket, approval, order, null);
			case "zero" -> body(ticket, approval, order, "0");
			case "negative" -> body(ticket, approval, order, "-1");
			case "float" -> body(ticket, approval, order, "4900.5");
			case "stringHundred" -> body(ticket, approval, order, "\"100\"");
			case "hundredPointZero" -> body(ticket, approval, order, "100.0");
			case "exponent" -> body(ticket, approval, order, "1e2");
			case "aboveLongMax" -> body(ticket, approval, order, "9223372036854775808");
			default -> body(ticket, approval, order, "\"4900\"");
		};

		var response = post(customer, json);

		assertThat(response.statusCode()).isEqualTo(422);
		if (!variant.startsWith("no")) { // refused by the integer check, not coerced into a long
			assertThat(response.body()).contains("amountCents must be a positive integer");
		}
		assertThat(refundsFor(order)).isZero();
		assertThat(approvalStatus(approval)).isEqualTo("APPROVED");
		assertThat(keyRows(approval)).isZero();
		assertThat(orderStatus(order)).isEqualTo("PAID");
	}

	// --- the approval's hash covers ticket, order and amount ---

	@Test
	void approvalHashCoversTicketOrderAndAmount() throws Exception {
		var approval = approved(ticket, order, 4900);
		var stored = jdbc.sql("SELECT request_hash FROM approval WHERE id = :id")
			.param("id", UUID.fromString(approval))
			.query(byte[].class)
			.single();
		var orderId = UUID.fromString(order);

		assertThat(approvalService.refundHash(ticket, orderId, 4900)).isEqualTo(stored);
		assertThat(approvalService.refundHash(newTicket(customer), orderId, 4900)).isNotEqualTo(stored);
		assertThat(approvalService.refundHash(ticket, UUID.fromString(newOrder(customer, 4900)), 4900))
			.isNotEqualTo(stored);
		assertThat(approvalService.refundHash(ticket, orderId, 4899)).isNotEqualTo(stored);
	}

	// --- the schema backs the rules ---

	@Test
	void databaseAllowsOneRefundPerApproval() throws Exception {
		var approval = approved(ticket, order, 1000);
		insertRefundDirectly(approval, 500);

		assertThatThrownBy(() -> insertRefundDirectly(approval, 500))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("refund_one_per_approval");
	}

	@Test
	void databaseRefusesAnApprovalOfAnotherCustomer() throws Exception {
		var approval = approved(ticket, order, 1000);
		var theirOrder = newOrder(other, 4900);
		var theirTicket = newTicket(other);

		assertThatThrownBy(() -> jdbc.sql("""
				INSERT INTO refund (customer_id, order_id, amount_cents, reason, status, ticket_id, approval_id)
				VALUES (:c, :o, 100, 'x', 'SUCCEEDED', :t, :a)""")
			.param("c", other.getId())
			.param("o", UUID.fromString(theirOrder))
			.param("t", theirTicket)
			.param("a", UUID.fromString(approval))
			.update()).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("refund_approval_same_customer_fkey");
	}

	// --- helpers ---

	private String newOrder(Customer owner, long cents) {
		var sub = owner.getId().equals(customer.getId()) ? subscription
				: subscriptions.save(new Subscription(owner, subscription.getPlan(), Subscription.Status.ACTIVE,
						Instant.parse("2026-12-29T10:00:00Z")));
		return orders.save(new CustomerOrder(owner, sub, cents, "USD", CustomerOrder.Status.PAID)).getId().toString();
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
	private String approved(String ticketId, String orderId, long cents) throws Exception {
		var id = requested(ticketId, orderId, cents);
		decide(id, "approve");
		return id;
	}

	private String requested(String ticketId, String orderId, long cents) throws Exception {
		var created = send(HttpRequest.newBuilder(uri("/api/v1/me/approvals"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString("{\"ticketId\":\"" + ticketId
					+ "\",\"action\":\"issue_refund\",\"targetId\":\"" + orderId + "\",\"params\":{\"orderId\":\""
					+ orderId + "\",\"amountCents\":" + cents
					+ "},\"reason\":\"Duplicate charge.\",\"policy\":\"duplicate-charge-policy\"}")));
		assertThat(created.statusCode()).isEqualTo(201);
		return JsonPath.read(created.body(), "$.approvalId");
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

	private HttpResponse<String> refund(String ticketId, String approvalId, String orderId, String amount)
			throws Exception {
		return refundAs(customer, ticketId, approvalId, orderId, amount);
	}

	private HttpResponse<String> refundAs(Customer as, String ticketId, String approvalId, String orderId,
			String amount) throws Exception {
		return post(as, body(ticketId, approvalId, orderId, amount));
	}

	private static String body(String ticketId, String approvalId, String orderId, String amount) {
		return "{\"ticketId\":\"" + ticketId + "\",\"approvalId\":\"" + approvalId + "\",\"orderId\":\"" + orderId
				+ "\"" + (amount == null ? "" : ",\"amountCents\":" + amount) + "}";
	}

	private HttpResponse<String> post(Customer as, String json) throws Exception {
		return send(HttpRequest.newBuilder(uri("/api/v1/me/refunds"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", as.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json)));
	}

	private void insertRefundDirectly(String approvalId, long cents) {
		jdbc.sql("""
				INSERT INTO refund (customer_id, order_id, amount_cents, reason, status, ticket_id, approval_id)
				VALUES (:c, :o, :amount, 'x', 'SUCCEEDED', :t, :a)""")
			.param("c", customer.getId())
			.param("o", UUID.fromString(order))
			.param("amount", cents)
			.param("t", ticket)
			.param("a", UUID.fromString(approvalId))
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
		throw new AssertionError("the refund request never waited on a lock");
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

	private int refundsFor(String orderId) {
		return jdbc.sql("SELECT count(*) FROM refund WHERE order_id = :o")
			.param("o", UUID.fromString(orderId))
			.query(Integer.class)
			.single();
	}

	private String orderStatus(String orderId) {
		return jdbc.sql("SELECT status FROM customer_order WHERE id = :id")
			.param("id", UUID.fromString(orderId))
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

	private int keyRows(String approvalId) {
		return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE action = 'issue_refund' AND target_id = :a")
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
