package com.rapportai.core.handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import com.rapportai.core.testsupport.PostgresContainerSupport;

/** escalate_to_human over HTTP: POST /api/v1/me/handoffs, guarded by idempotency_keys. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HandoffWriteIT extends PostgresContainerSupport {

	@Autowired
	Environment env;

	@Autowired
	CustomerRepository customers;

	@Autowired
	JdbcClient jdbc;

	private final HttpClient http = HttpClient.newHttpClient();

	private Customer customerA;

	private Customer customerB;

	private String ticketA;

	@BeforeEach
	void seed() {
		// Requests commit, so each test gets fresh customers and its own ticket owned by customer A.
		var run = UUID.randomUUID();
		customerA = customers.save(new Customer("a-" + run + "@example.com", "Customer A"));
		customerB = customers.save(new Customer("b-" + run + "@example.com", "Customer B"));
		ticketA = "T-" + run;
		jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
			.param("t", ticketA)
			.param("c", customerA.getId())
			.update();
	}

	// 1. First request: 201, a handoff id, no replay header, one handoff and one key row.
	@Test
	void firstHandoffIsRecorded() throws Exception {
		var response = post(customerA, handoff(ticketA, "no_policy", "Refund asked; no policy covers it."));

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(JsonPath.<String>read(response.body(), "$.handoffId")).isNotBlank();
		assertThat(JsonPath.<String>read(response.body(), "$.ticketId")).isEqualTo(ticketA);
		assertThat(JsonPath.<String>read(response.body(), "$.reason")).isEqualTo("no_policy");
		assertThat(JsonPath.<String>read(response.body(), "$.createdAt")).isNotBlank();
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(handoffsFor(customerA)).isEqualTo(1);
		assertThat(keyRowsFor(customerA)).isEqualTo(1);
	}

	// 2. Replay: same request again -> same 201 and body + header, still one handoff.
	@Test
	void replayReturnsTheSameHandoffAndTheReplayHeader() throws Exception {
		var body = handoff(ticketA, "no_policy", "Refund asked; no policy covers it.");

		var first = post(customerA, body);
		var second = post(customerA, body);

		assertThat(second.statusCode()).isEqualTo(201);
		assertThat(second.headers().firstValue("Idempotent-Replayed")).hasValue("true");
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(handoffsFor(customerA)).isEqualTo(1);
	}

	// 3. Same ticket, different reason: 409 problem+json; the first reason stays.
	@Test
	void differentReasonOnTheSameTicketIsAConflict() throws Exception {
		post(customerA, handoff(ticketA, "llm_unavailable", "Triage did not complete."));

		var conflict = post(customerA, handoff(ticketA, "no_policy", "Refund asked; no policy covers it."));

		assertThat(conflict.statusCode()).isEqualTo(409);
		assertThat(conflict.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(handoffsFor(customerA)).isEqualTo(1);
		assertThat(storedColumn("reason")).isEqualTo("llm_unavailable");
	}

	// 4. Same reason, different summary: a replay (the summary is not part of the hash); first summary kept.
	@Test
	void sameReasonWithADifferentSummaryReplaysAndKeepsTheFirstSummary() throws Exception {
		var first = post(customerA, handoff(ticketA, "step_limit", "First run summary."));

		var rerun = post(customerA, handoff(ticketA, "step_limit", "A differently worded summary."));

		assertThat(rerun.statusCode()).isEqualTo(201);
		assertThat(rerun.headers().firstValue("Idempotent-Replayed")).hasValue("true");
		assertThat(rerun.body()).isEqualTo(first.body());
		assertThat(handoffsFor(customerA)).isEqualTo(1);
		assertThat(storedColumn("summary")).isEqualTo("First run summary.");
	}

	// 5. Concurrent identical requests record exactly one handoff; everyone gets the same id.
	@Test
	void concurrentIdenticalRequestsRecordExactlyOneHandoff() throws Exception {
		int threads = 8; // below the connection pool size (10), so each request has a connection
		var body = handoff(ticketA, "no_policy", "Refund asked; no policy covers it.");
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
				ids.add(JsonPath.read(response.body(), "$.handoffId"));
			}

			assertThat(ids).hasSize(1);
			assertThat(handoffsFor(customerA)).isEqualTo(1);
		}
		finally {
			pool.shutdownNow();
		}
	}

	// 6. Customer B can't escalate, replay or see customer A's handoff.
	@Test
	void anotherCustomerCannotUseThisCustomersTicket() throws Exception {
		var body = handoff(ticketA, "no_policy", "Refund asked; no policy covers it.");
		String idA = JsonPath.read(post(customerA, body).body(), "$.handoffId");

		var forB = post(customerB, body);

		assertThat(forB.statusCode()).isEqualTo(404);
		assertThat(forB.body()).doesNotContain(idA);
		assertThat(handoffsFor(customerB)).isZero();
		assertThat(keyRowsFor(customerB)).isZero();
	}

	// 7. A ticket that doesn't exist: 404 and no key row.
	@Test
	void unknownTicketIs404AndLeavesNoKeyRow() throws Exception {
		var response = post(customerA, handoff("T-missing-" + UUID.randomUUID(), "no_policy", "A summary."));

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(keyRowsFor(customerA)).isZero();
	}

	// 8. Invalid input: 422 problem+json, nothing written.
	@ParameterizedTest
	@ValueSource(strings = { "unknown-reason", "missing-reason", "blank-summary", "long-summary", "long-emoji-summary",
			"missing-ticket" })
	void invalidInputIs422AndLeavesNoKeyRow(String kind) throws Exception {
		String json = switch (kind) {
			case "unknown-reason" -> handoff(ticketA, "unknown", "A summary.");
			case "missing-reason" -> "{\"ticketId\":\"" + ticketA + "\",\"summary\":\"A summary.\"}";
			case "blank-summary" -> handoff(ticketA, "no_policy", "   ");
			case "long-summary" -> handoff(ticketA, "no_policy", "x".repeat(1001));
			case "long-emoji-summary" -> handoff(ticketA, "no_policy", "😀".repeat(1001));
			default -> "{\"reason\":\"no_policy\",\"summary\":\"A summary.\"}";
		};

		var response = post(customerA, json);

		assertThat(response.statusCode()).isEqualTo(422);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(keyRowsFor(customerA)).isZero();
		assertThat(handoffsFor(customerA)).isZero();
	}

	// 8b. Length is counted in characters (code points), like Python's len(): 1,000 emoji fit.
	@Test
	void summaryOfOneThousandEmojiIsAccepted() throws Exception {
		var emoji = "😀".repeat(1000); // 1,000 code points, 2,000 UTF-16 units

		var response = post(customerA, handoff(ticketA, "no_policy", emoji));

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(storedColumn("summary")).isEqualTo(emoji);
	}

	// 9. No service key: 401 from the session filter.
	@Test
	void missingServiceKeyIs401() throws Exception {
		var response = http.send(HttpRequest.newBuilder(uri("/api/v1/me/handoffs"))
			.header("X-Customer-Id", customerA.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(handoff(ticketA, "no_policy", "A summary.")))
			.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(401);
		assertThat(handoffsFor(customerA)).isZero();
	}

	// 10. The database enforces the reason list and ticket ownership on its own.
	@Test
	void databaseRejectsAnUnknownReasonAndAForeignTicket() {
		assertThatThrownBy(() -> insertDirectly(customerA, ticketA, "made_up_reason"))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> insertDirectly(customerB, ticketA, "no_policy"))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseAcceptsEveryAgentHandoffReason() {
		var reasons = List.of("out_of_scope", "unknown_tool", "empty_answer", "step_limit", "llm_unavailable",
				"llm_error", "unsupported_claim", "unsupported_citation", "no_policy", "tool_invalid_input",
				"tool_unauthorized", "tool_forbidden", "tool_not_found", "tool_backend_error", "tool_conflict",
				"refund_out_of_window", "refund_exceeds_charge", "not_a_duplicate", "plan_not_allowed",
				"multiple_approvals", "approval_rejected", "approval_expired");
		for (String reason : reasons) {
			var ticket = "T-" + UUID.randomUUID();
			jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
				.param("t", ticket)
				.param("c", customerA.getId())
				.update();
			insertDirectly(customerA, ticket, reason);
		}
		assertThat(handoffsFor(customerA)).isEqualTo(reasons.size());
		assertThat(HandoffReasons.ALL).containsExactlyInAnyOrderElementsOf(reasons);
	}

	private void insertDirectly(Customer customer, String ticket, String reason) {
		jdbc.sql("INSERT INTO handoff (customer_id, ticket_id, reason, summary) VALUES (:c, :t, :r, 'x')")
			.param("c", customer.getId())
			.param("t", ticket)
			.param("r", reason)
			.update();
	}

	private HttpResponse<String> post(Customer customer, String json) throws Exception {
		return http.send(HttpRequest.newBuilder(uri("/api/v1/me/handoffs"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json))
			.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static String handoff(String ticketId, String reason, String summary) {
		return "{\"ticketId\":\"" + ticketId + "\",\"reason\":\"" + reason + "\",\"summary\":\"" + summary + "\"}";
	}

	private long handoffsFor(Customer customer) {
		return jdbc.sql("SELECT count(*) FROM handoff WHERE customer_id = :c")
			.param("c", customer.getId())
			.query(Long.class)
			.single();
	}

	private long keyRowsFor(Customer customer) {
		return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE customer_id = :c")
			.param("c", customer.getId())
			.query(Long.class)
			.single();
	}

	private String storedColumn(String column) {
		return jdbc.sql("SELECT " + column + " FROM handoff WHERE ticket_id = :t")
			.param("t", ticketA)
			.query(String.class)
			.single();
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}
}
