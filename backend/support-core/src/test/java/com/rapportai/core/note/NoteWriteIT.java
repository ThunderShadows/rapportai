package com.rapportai.core.note;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.jdbc.core.simple.JdbcClient;

import com.jayway.jsonpath.JsonPath;
import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;

/** add_note over HTTP: POST /api/v1/me/notes, guarded by idempotency_keys. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class NoteWriteIT extends PostgresContainerSupport {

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

	// 1. First request: 201, a note id, no replay header, one note and one key row.
	@Test
	void firstNoteIsCreated() throws Exception {
		var response = post(customerA, note(ticketA, "Duplicate charge confirmed."));

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(JsonPath.<String>read(response.body(), "$.noteId")).isNotBlank();
		assertThat(JsonPath.<String>read(response.body(), "$.ticketId")).isEqualTo(ticketA);
		assertThat(JsonPath.<String>read(response.body(), "$.createdAt")).isNotBlank();
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(notesFor(customerA)).isEqualTo(1);
		assertThat(keyRowsFor(customerA)).isEqualTo(1);
	}

	// 2. Replay: same request again -> same 201 and body (same note id, original createdAt) + header.
	@Test
	void replayReturnsTheSameNoteAndTheReplayHeader() throws Exception {
		var body = note(ticketA, "Duplicate charge confirmed.");

		var first = post(customerA, body);
		var second = post(customerA, body);

		assertThat(second.statusCode()).isEqualTo(201);
		assertThat(second.headers().firstValue("Idempotent-Replayed")).hasValue("true");
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(notesFor(customerA)).isEqualTo(1);
	}

	// 3. A different note on the same ticket: 409 problem+json and nothing changes.
	@Test
	void differentNoteOnTheSameTicketIsAConflict() throws Exception {
		var first = post(customerA, note(ticketA, "Duplicate charge confirmed."));

		var conflict = post(customerA, note(ticketA, "Something else entirely."));

		assertThat(conflict.statusCode()).isEqualTo(409);
		assertThat(conflict.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(notesFor(customerA)).isEqualTo(1);
		String stored = jdbc.sql("SELECT response_body::text FROM idempotency_keys WHERE customer_id = :c")
			.param("c", customerA.getId())
			.query(String.class)
			.single();
		assertThat(stored).isEqualTo(first.body());
	}

	// 4. Concurrent identical requests create exactly one note; everyone gets the same note id.
	@Test
	void concurrentIdenticalRequestsCreateExactlyOneNote() throws Exception {
		int threads = 8; // below the connection pool size (10), so each request has a connection
		var body = note(ticketA, "Duplicate charge confirmed.");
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
			var noteIds = new HashSet<String>();
			for (var future : futures) {
				var response = future.get();
				assertThat(response.statusCode()).isEqualTo(201);
				noteIds.add(JsonPath.read(response.body(), "$.noteId"));
			}

			assertThat(noteIds).hasSize(1);
			assertThat(notesFor(customerA)).isEqualTo(1);
		}
		finally {
			pool.shutdownNow();
		}
	}

	// 5. Customer B can't write to, replay, or see customer A's note.
	@Test
	void anotherCustomerCannotUseThisCustomersTicket() throws Exception {
		var body = note(ticketA, "Duplicate charge confirmed.");
		var forA = post(customerA, body);
		String noteIdA = JsonPath.read(forA.body(), "$.noteId");

		var forB = post(customerB, body);

		assertThat(forB.statusCode()).isEqualTo(404);
		assertThat(forB.body()).doesNotContain(noteIdA);
		assertThat(forB.headers().firstValue("Idempotent-Replayed")).isEmpty();
		assertThat(notesFor(customerB)).isZero();
		assertThat(keyRowsFor(customerB)).isZero();
	}

	// 6. A ticket that doesn't exist: 404 and no key row.
	@Test
	void unknownTicketIs404AndLeavesNoKeyRow() throws Exception {
		var response = post(customerA, note("T-does-not-exist-" + UUID.randomUUID(), "A note."));

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(keyRowsFor(customerA)).isZero();
	}

	// 7. Invalid input: 422 problem+json and no key row.
	@ParameterizedTest
	@ValueSource(strings = { "blank-body", "missing-ticket", "long-body", "long-ticket" })
	void invalidInputIs422AndLeavesNoKeyRow(String kind) throws Exception {
		String json = switch (kind) {
			case "blank-body" -> note(ticketA, "   ");
			case "missing-ticket" -> "{\"body\":\"A note.\"}";
			case "long-body" -> note(ticketA, "x".repeat(4001));
			default -> note("T".repeat(129), "A note.");
		};

		var response = post(customerA, json);

		assertThat(response.statusCode()).isEqualTo(422);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
		assertThat(keyRowsFor(customerA)).isZero();
		assertThat(notesFor(customerA)).isZero();
	}

	// 8. No service key: 401 from the session filter.
	@Test
	void missingServiceKeyIs401() throws Exception {
		var response = http.send(HttpRequest.newBuilder(uri("/api/v1/me/notes"))
			.header("X-Customer-Id", customerA.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(note(ticketA, "A note.")))
			.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(401);
		assertThat(notesFor(customerA)).isZero();
	}

	private HttpResponse<String> post(Customer customer, String json) throws Exception {
		return http.send(HttpRequest.newBuilder(uri("/api/v1/me/notes"))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", customer.getId().toString())
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(json))
			.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static String note(String ticketId, String body) {
		return "{\"ticketId\":\"" + ticketId + "\",\"body\":\"" + body + "\"}";
	}

	private long notesFor(Customer customer) {
		return jdbc.sql("SELECT count(*) FROM note WHERE customer_id = :c")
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

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}
}
