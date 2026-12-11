package com.rapportai.core.approval;

import static org.assertj.core.api.Assertions.assertThat;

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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

/** Approve and reject: POST /api/v1/approvals/{id}/approve|reject with the approver key only. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApprovalDecisionIT extends PostgresContainerSupport {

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

	private Customer customer;

	private String approvalId;

	@BeforeEach
	void seed() throws Exception {
		var run = UUID.randomUUID();
		customer = customers.save(new Customer("a-" + run + "@example.com", "Customer A"));
		var plan = plans.save(new Plan("pro-" + run, "Pro", 4900, "USD", BillingInterval.MONTH));
		var sub = subscriptions.save(
				new Subscription(customer, plan, Subscription.Status.ACTIVE, Instant.parse("2026-12-29T10:00:00Z")));
		var order = orders.save(new CustomerOrder(customer, sub, 4900, "USD", CustomerOrder.Status.PAID))
			.getId()
			.toString();
		var ticket = "T-" + run;
		jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
			.param("t", ticket)
			.param("c", customer.getId())
			.update();
		var created = send(HttpRequest.newBuilder(uri("/api/v1/me/approvals"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString("{\"ticketId\":\"" + ticket
					+ "\",\"action\":\"issue_refund\",\"targetId\":\"" + order + "\",\"params\":{\"orderId\":\"" + order
					+ "\",\"amountCents\":4900},\"reason\":\"Duplicate charge.\",\"policy\":\"duplicate-charge-policy\"}")));
		assertThat(created.statusCode()).isEqualTo(201);
		approvalId = JsonPath.read(created.body(), "$.approvalId");
	}

	// 1. The approver key alone (no service key, no customer) approves: 200 with the decider and note.
	@Test
	void approverApprovesWithTheApproverKeyAlone() throws Exception {
		var response = decide("approve", "alice", "{\"note\":\"Checked the two charges.\"}");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("APPROVED");
		assertThat(JsonPath.<String>read(response.body(), "$.decidedBy")).isEqualTo("alice");
		assertThat(JsonPath.<String>read(response.body(), "$.decidedAt")).isNotBlank();
		assertThat(JsonPath.<String>read(response.body(), "$.decisionNote")).isEqualTo("Checked the two charges.");
		assertThat(column("status")).isEqualTo("APPROVED");
		assertThat(column("decided_by")).isEqualTo("alice");
	}

	@Test
	void approverRejectsWithoutANote() throws Exception {
		var response = decide("reject", "alice", null);

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("REJECTED");
		assertThat(column("decision_note")).isNull();
	}

	// 2. The same decision again (even from another approver id): 200 with the stored result.
	@ParameterizedTest
	@ValueSource(strings = { "approve", "reject" })
	void sameDecisionAgainReturnsTheStoredResult(String decision) throws Exception {
		var first = decide(decision, "alice", "{\"note\":\"First.\"}");

		var again = decide(decision, "bob", "{\"note\":\"Second.\"}");

		assertThat(again.statusCode()).isEqualTo(200);
		assertThat(again.body()).isEqualTo(first.body());
		assertThat(column("decided_by")).isEqualTo("alice");
		assertThat(column("decision_note")).isEqualTo("First.");
	}

	// 3. The opposite decision after one was made: 409, the first decision stays.
	@Test
	void oppositeDecisionIsAConflict() throws Exception {
		decide("approve", "alice", null);

		var reject = decide("reject", "bob", null);

		assertThat(reject.statusCode()).isEqualTo(409);
		assertThat(reject.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(column("status")).isEqualTo("APPROVED");
		assertThat(column("decided_by")).isEqualTo("alice");
	}

	@Test
	void approveAfterRejectIsAConflict() throws Exception {
		decide("reject", "alice", null);

		assertThat(decide("approve", "bob", null).statusCode()).isEqualTo(409);
		assertThat(column("status")).isEqualTo("REJECTED");
	}

	// 4. A PENDING row past expires_at becomes EXPIRED (no decider) and the decision is 409.
	@ParameterizedTest
	@ValueSource(strings = { "approve", "reject" })
	void decidingAnExpiredPendingApprovalMarksItExpired(String decision) throws Exception {
		pushPastExpiry();

		var response = decide(decision, "alice", null);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(column("status")).isEqualTo("EXPIRED");
		assertThat(column("decided_by")).isNull();
		assertThat(column("decided_at")).isNull();
	}

	// 5. A decided row past expires_at keeps its status and decider; the same decision is still 200.
	@Test
	void decidedApprovalPastExpiryKeepsItsDecision() throws Exception {
		var first = decide("approve", "alice", null);
		pushPastExpiry();

		var again = decide("approve", "bob", null);
		var opposite = decide("reject", "bob", null);

		assertThat(again.statusCode()).isEqualTo(200);
		for (var field : List.of("$.status", "$.decidedBy", "$.decidedAt")) { // the test moved the dates
			assertThat(JsonPath.<String>read(again.body(), field)).isEqualTo(JsonPath.read(first.body(), field));
		}
		assertThat(opposite.statusCode()).isEqualTo(409);
		assertThat(column("status")).isEqualTo("APPROVED");
		assertThat(column("decided_by")).isEqualTo("alice");
	}

	@Test
	void rejectedApprovalPastExpiryKeepsItsDecision() throws Exception {
		decide("reject", "alice", null);
		pushPastExpiry();

		assertThat(decide("reject", "bob", null).statusCode()).isEqualTo(200);
		assertThat(column("status")).isEqualTo("REJECTED");
	}

	@Test
	void executedApprovalCannotBeDecidedAgain() throws Exception {
		decide("approve", "alice", null);
		jdbc.sql("UPDATE approval SET status = 'EXECUTED' WHERE id = :id").param("id", UUID.fromString(approvalId)).update();

		assertThat(decide("approve", "alice", null).statusCode()).isEqualTo(409);
		assertThat(decide("reject", "alice", null).statusCode()).isEqualTo(409);
		assertThat(column("status")).isEqualTo("EXECUTED");
	}

	// 6. GET reports EXPIRED for a PENDING row past expires_at; the row itself is not changed by a read.
	@Test
	void getReportsExpiredForAnUndecidedApprovalPastItsExpiry() throws Exception {
		pushPastExpiry();

		var response = send(HttpRequest.newBuilder(uri("/api/v1/me/approvals/" + approvalId))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.GET());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("EXPIRED");
		assertThat(column("status")).isEqualTo("PENDING");
	}

	@Test
	void unknownApprovalIs404() throws Exception {
		var response = send(decision(UUID.randomUUID().toString(), "approve", null)
			.header("X-Approver-Key", APPROVER_API_KEY)
			.header("X-Approver-Id", "alice"));

		assertThat(response.statusCode()).isEqualTo(404);
	}

	// 7. Auth on approve and reject: 401 without a valid approver key or approver id, 403 for the agent's key.
	@ParameterizedTest
	@ValueSource(strings = { "no-headers", "wrong-approver-key", "approver-id-missing", "approver-id-blank",
			"approver-id-too-long", "wrong-key-with-service-key" })
	void decisionsWithoutAValidApproverAre401(String variant) throws Exception {
		var request = decision(approvalId, "approve", null);
		switch (variant) {
			case "wrong-approver-key" -> request.header("X-Approver-Key", "wrong").header("X-Approver-Id", "alice");
			case "approver-id-missing" -> request.header("X-Approver-Key", APPROVER_API_KEY);
			case "approver-id-blank" -> request.header("X-Approver-Key", APPROVER_API_KEY).header("X-Approver-Id", " ");
			case "approver-id-too-long" ->
				request.header("X-Approver-Key", APPROVER_API_KEY).header("X-Approver-Id", "a".repeat(129));
			case "wrong-key-with-service-key" -> request.header("X-Approver-Key", "wrong")
				.header("X-Approver-Id", "alice")
				.header("X-Service-Key", SERVICE_API_KEY);
			default -> {
			}
		}

		var response = send(request);

		assertThat(response.statusCode()).as(variant).isEqualTo(401);
		assertThat(column("status")).isEqualTo("PENDING");
	}

	@Test
	void theAgentsServiceKeyCannotDecide() throws Exception {
		var response = send(decision(approvalId, "approve", null).header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString()));

		assertThat(response.statusCode()).isEqualTo(403);
		assertThat(column("status")).isEqualTo("PENDING");
	}

	@Test
	void approverIdOf128CharactersIsAccepted() throws Exception {
		var response = decide("approve", "a".repeat(128), null);

		assertThat(response.statusCode()).isEqualTo(200);
	}

	// 8. The approver key opens only approve and reject; every other /api/ path still needs the service key.
	@ParameterizedTest
	@ValueSource(strings = { "/api/v1/me/customer", "/api/v1/me/approvals/", "/api/v1/kb/search?q=refund" })
	void theApproverKeyDoesNotOpenOtherApiPaths(String path) throws Exception {
		var target = path.endsWith("/") ? path + approvalId : path;

		var response = send(HttpRequest.newBuilder(uri(target))
			.header("X-Approver-Key", APPROVER_API_KEY)
			.header("X-Approver-Id", "alice")
			.header("X-Customer-Id", customer.getId().toString())
			.GET());

		assertThat(response.statusCode()).as(path).isEqualTo(401);
	}

	// 9. Decision note: optional, at most 1,000 characters (code points).
	@Test
	void decisionNoteLongerThan1000CharactersIs422() throws Exception {
		var response = decide("approve", "alice", "{\"note\":\"" + "x".repeat(1001) + "\"}");

		assertThat(response.statusCode()).isEqualTo(422);
		assertThat(column("status")).isEqualTo("PENDING");
	}

	@Test
	void decisionNoteOf1000EmojiIsAccepted() throws Exception {
		var response = decide("approve", "alice", "{\"note\":\"" + "😀".repeat(1000) + "\"}");

		assertThat(response.statusCode()).isEqualTo(200);
	}

	// 10. Concurrent approve and reject: exactly one decision wins; the rest agree with it or get 409.
	@Test
	void concurrentApproveAndRejectHaveExactlyOneWinner() throws Exception {
		int threads = 8; // below the connection pool size (10)
		var start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<HttpResponse<String>>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				var action = i % 2 == 0 ? "approve" : "reject";
				var approver = "approver-" + i;
				futures.add(pool.submit(() -> {
					start.await();
					return decide(action, approver, null);
				}));
			}
			start.countDown();
			for (var future : futures) {
				future.get(); // every request has finished before the winner is read
			}

			var winner = column("status");
			var winningAction = winner.equals("APPROVED") ? "approve" : "reject";
			for (int i = 0; i < threads; i++) {
				var response = futures.get(i).get();
				var action = i % 2 == 0 ? "approve" : "reject";
				assertThat(response.statusCode()).isEqualTo(action.equals(winningAction) ? 200 : 409);
			}
			assertThat(winner).isIn("APPROVED", "REJECTED");
			var decidedBy = column("decided_by");
			for (int i = 0; i < threads; i++) {
				var response = futures.get(i).get();
				if (response.statusCode() == 200) {
					assertThat(JsonPath.<String>read(response.body(), "$.decidedBy")).isEqualTo(decidedBy);
				}
			}
		}
		finally {
			pool.shutdownNow();
		}
	}

	// 11. Odd spellings of the same path: both filters see the path the controller routes on, so the
	// agent's key never decides through an approver route, and the approver key never opens a /me route.
	@ParameterizedTest
	@ValueSource(strings = { "/api/v1/%61pprovals/ID/approve", "/api/v1/approvals;x=1/ID/approve",
			"/api/v1/approvals/ID;x=1/approve", "//api/v1/approvals/ID/approve", "/api//v1/approvals/ID/approve",
			"/api/v1/me/../approvals/ID/approve", "/api/v1/me/%2e%2e/approvals/ID/approve",
			"/api/v1%2Fapprovals/ID/approve", "/api/v1/approvals%2FID/approve" })
	void theAgentsKeyNeverDecidesThroughAnOddPath(String path) throws Exception {
		var response = send(HttpRequest.newBuilder(uri(path.replace("ID", approvalId)))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.POST(HttpRequest.BodyPublishers.noBody()));

		assertThat(response.statusCode()).as(path).isEqualTo(400);
		assertThat(column("status")).as(path).isEqualTo("PENDING");
	}

	@ParameterizedTest
	@ValueSource(strings = { "//api/v1/me/customer", "/api//v1/me/customer", "/api/v1/me;x=1/customer",
			"/api/v1/%6De/customer", "/api/v1/approvals/../me/customer", "/api/v1/approvals/%2e%2e/me/customer",
			"/api;x=1/v1/me/customer" })
	void theApproverKeyNeverOpensACustomerRouteThroughAnOddPath(String path) throws Exception {
		var response = send(HttpRequest.newBuilder(uri(path))
			.header("X-Approver-Key", APPROVER_API_KEY)
			.header("X-Approver-Id", "alice")
			.header("X-Customer-Id", customer.getId().toString())
			.GET());

		assertThat(response.statusCode()).as(path).isEqualTo(400);
		assertThat(response.body()).as(path).doesNotContain(customer.getEmail());
	}

	@ParameterizedTest
	@ValueSource(strings = { "//api/v1/me/customer", "/api//v1/me/customer", "/api/v1/me;x=1/customer",
			"/api/v1/%6De/customer" })
	void noHeadersNeverReachACustomerRouteThroughAnOddPath(String path) throws Exception {
		var response = send(HttpRequest.newBuilder(uri(path)).GET());

		assertThat(response.statusCode()).as(path).isEqualTo(400);
	}

	@Test
	void anEncodedQueryStringIsStillAllowed() throws Exception {
		var response = send(HttpRequest.newBuilder(uri("/api/v1/kb/search?q=two%20charges"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.GET());

		assertThat(response.statusCode()).isEqualTo(200);
	}

	// --- helpers ---

	private HttpResponse<String> decide(String action, String approverId, String json) throws Exception {
		return send(decision(approvalId, action, json).header("X-Approver-Key", APPROVER_API_KEY)
			.header("X-Approver-Id", approverId));
	}

	private HttpRequest.Builder decision(String id, String action, String json) {
		var builder = HttpRequest.newBuilder(uri("/api/v1/approvals/" + id + "/" + action));
		if (json == null) {
			return builder.POST(HttpRequest.BodyPublishers.noBody());
		}
		return builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
	}

	private void pushPastExpiry() {
		jdbc.sql("UPDATE approval SET created_at = now() - interval '4 days', expires_at = now() - interval '1 day' "
				+ "WHERE id = :id").param("id", UUID.fromString(approvalId)).update();
	}

	private String column(String name) {
		return jdbc.sql("SELECT " + name + "::text FROM approval WHERE id = :id")
			.param("id", UUID.fromString(approvalId))
			.query((rs, row) -> rs.getString(1))
			.list()
			.get(0);
	}

	private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
		return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}
}
