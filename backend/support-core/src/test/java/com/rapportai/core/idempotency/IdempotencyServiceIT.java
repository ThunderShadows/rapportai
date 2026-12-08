package com.rapportai.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.rapportai.core.common.NotFoundException;
import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;

/**
 * The idempotency guard around a write, against real Postgres. The side effect here is test-only:
 * it inserts a note row in the same transaction, the way add_note will in the next PR.
 */
@SpringBootTest
class IdempotencyServiceIT extends PostgresContainerSupport {

	@Autowired
	IdempotencyService idempotency;

	@Autowired
	CustomerRepository customers;

	@Autowired
	JdbcClient jdbc;

	private final AtomicInteger sideEffects = new AtomicInteger();

	private Customer customerA;

	private Customer customerB;

	private String ticket;

	record NoteRequest(String ticketId, String body) {
	}

	@BeforeEach
	void seed() {
		// Tests commit their data, so every test uses fresh customers and a fresh ticket.
		var run = UUID.randomUUID();
		customerA = customers.save(new Customer("a-" + run + "@example.com", "Customer A"));
		customerB = customers.save(new Customer("b-" + run + "@example.com", "Customer B"));
		ticket = "T-" + run;
	}

	// 1. First request: one side effect, one key row, the response stored.
	@Test
	void firstRequestRunsTheSideEffectOnceAndStoresTheResponse() {
		var result = idempotency.execute(key(customerA), new NoteRequest(ticket, "Duplicate charge"),
				addNote(customerA, "Duplicate charge"));

		assertThat(result.status()).isEqualTo(201);
		assertThat(result.replayed()).isFalse();
		assertThat(sideEffects).hasValue(1);
		assertThat(notesFor(customerA)).isEqualTo(1);
		assertThat(storedStatus(customerA)).isEqualTo(201);
	}

	// 2. Replay: the same request twice changes the backend exactly once.
	@Test
	void sameRequestTwiceReplaysTheStoredResponse() {
		var request = new NoteRequest(ticket, "Duplicate charge");

		var first = idempotency.execute(key(customerA), request, addNote(customerA, "Duplicate charge"));
		var second = idempotency.execute(key(customerA), request, addNote(customerA, "Duplicate charge"));

		assertThat(second.replayed()).isTrue();
		assertThat(second.status()).isEqualTo(first.status());
		assertThat(second.body()).isEqualTo(first.body());
		assertThat(sideEffects).hasValue(1);
		assertThat(notesFor(customerA)).isEqualTo(1);
	}

	// 3. Same key, different request: conflict, and nothing changes.
	@Test
	void sameKeyWithADifferentRequestIsAConflict() {
		idempotency.execute(key(customerA), new NoteRequest(ticket, "Duplicate charge"),
				addNote(customerA, "Duplicate charge"));

		assertThatThrownBy(() -> idempotency.execute(key(customerA), new NoteRequest(ticket, "Something else"),
				addNote(customerA, "Something else")))
			.isInstanceOf(IdempotencyConflictException.class);
		assertThat(sideEffects).hasValue(1);
		assertThat(notesFor(customerA)).isEqualTo(1);
	}

	// 4. Canonical hash: field order doesn't matter; the text itself is never trimmed; no floats.
	@Test
	void fieldOrderDoesNotChangeTheHash() {
		Map<String, Object> ordered = new LinkedHashMap<>();
		ordered.put("ticketId", ticket);
		ordered.put("amountCents", 4900);
		Map<String, Object> reversed = new LinkedHashMap<>();
		reversed.put("amountCents", 4900);
		reversed.put("ticketId", ticket);

		idempotency.execute(key(customerA), ordered, addNote(customerA, "x"));
		var replay = idempotency.execute(key(customerA), reversed, addNote(customerA, "x"));

		assertThat(replay.replayed()).isTrue();
		assertThat(sideEffects).hasValue(1);
	}

	@Test
	void noteTextIsNotNormalisedSoATrailingSpaceIsADifferentRequest() {
		idempotency.execute(key(customerA), new NoteRequest(ticket, "Duplicate charge"),
				addNote(customerA, "Duplicate charge"));

		assertThatThrownBy(() -> idempotency.execute(key(customerA), new NoteRequest(ticket, "Duplicate charge "),
				addNote(customerA, "Duplicate charge ")))
			.isInstanceOf(IdempotencyConflictException.class);
	}

	@Test
	void floatsAreRejectedBeforeAnyKeyRowIsWritten() {
		assertThatThrownBy(() -> idempotency.execute(key(customerA), Map.of("amount", 49.0), addNote(customerA, "x")))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(keyRowsFor(customerA)).isZero();
		assertThat(sideEffects).hasValue(0);
	}

	// 5. Concurrent duplicates: the second insert waits on the primary key, then replays.
	@Test
	void concurrentDuplicatesRunTheSideEffectExactlyOnce() throws Exception {
		int threads = 8;
		var request = new NoteRequest(ticket, "Duplicate charge");
		var start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<IdempotentResult>> results = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				results.add(pool.submit(() -> {
					start.await();
					return idempotency.execute(key(customerA), request, slow(addNote(customerA, "Duplicate charge")));
				}));
			}
			start.countDown();
			List<String> bodies = new ArrayList<>();
			for (var result : results) {
				bodies.add(result.get().body());
			}

			assertThat(sideEffects).hasValue(1);
			assertThat(notesFor(customerA)).isEqualTo(1);
			assertThat(bodies).hasSize(threads).allMatch(body -> body.equals(bodies.get(0)));
		}
		finally {
			pool.shutdownNow();
		}
	}

	// 6. Tenant scope: another customer's identical key never sees this customer's response.
	@Test
	void anotherCustomerNeverGetsThisCustomersStoredResponse() {
		var request = new NoteRequest(ticket, "Duplicate charge");

		var forA = idempotency.execute(key(customerA), request, addNote(customerA, "Duplicate charge"));
		var forB = idempotency.execute(key(customerB), request, addNote(customerB, "Duplicate charge"));

		assertThat(forB.replayed()).isFalse();
		assertThat(forB.body()).isNotEqualTo(forA.body());
		assertThat(notesFor(customerB)).isEqualTo(1);
	}

	// 7. A failed write (e.g. a target that isn't this customer's) leaves no key row behind.
	@Test
	void failedSideEffectRollsBackTheKeyRowSoACorrectedRetryRuns() {
		Supplier<StoredResponse> wrongTarget = () -> {
			throw new NotFoundException("Order not found.");
		};

		assertThatThrownBy(() -> idempotency.execute(key(customerA), new NoteRequest(ticket, "bad"), wrongTarget))
			.isInstanceOf(NotFoundException.class);
		assertThat(keyRowsFor(customerA)).isZero();

		var retry = idempotency.execute(key(customerA), new NoteRequest(ticket, "good"), addNote(customerA, "good"));
		assertThat(retry.replayed()).isFalse();
		assertThat(notesFor(customerA)).isEqualTo(1);
	}

	@Test
	void committedKeyRowsAlwaysHaveBothResponseColumnsFilled() {
		idempotency.execute(key(customerA), new NoteRequest(ticket, "x"), addNote(customerA, "x"));
		assertThatThrownBy(() -> idempotency.execute(new IdempotencyKey(customerA.getId(), ticket,
				WriteAction.ADD_NOTE, "other"), new NoteRequest(ticket, "y"), () -> null))
			.isInstanceOf(IllegalStateException.class);

		long incomplete = jdbc.sql("""
				SELECT count(*) FROM idempotency_keys
				WHERE customer_id = :c AND (response_status IS NULL OR response_body IS NULL)""")
			.param("c", customerA.getId())
			.query(Long.class)
			.single();
		assertThat(keyRowsFor(customerA)).isEqualTo(1);
		assertThat(incomplete).isZero();
	}

	// 8. Schema: tenant-scoped primary key, and ticket_id checked in SQL too.
	@Test
	void primaryKeyIsCustomerTicketActionTarget() {
		List<String> columns = jdbc.sql("""
				SELECT a.attname FROM pg_index i
				JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey)
				WHERE i.indrelid = 'idempotency_keys'::regclass AND i.indisprimary
				ORDER BY array_position(i.indkey, a.attnum)""")
			.query(String.class)
			.list();

		assertThat(columns).containsExactly("customer_id", "ticket_id", "action", "target_id");
	}

	@Test
	void blankOrOverlongTicketIdIsRejectedInJavaAndInSql() {
		assertThatThrownBy(() -> new IdempotencyKey(customerA.getId(), " ", WriteAction.ADD_NOTE, "t"))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new IdempotencyKey(customerA.getId(), "T".repeat(129), WriteAction.ADD_NOTE, "t"))
			.isInstanceOf(IllegalArgumentException.class);

		for (String badTicket : List.of(" ", "T".repeat(129))) {
			assertThatThrownBy(() -> jdbc.sql("""
					INSERT INTO idempotency_keys (customer_id, ticket_id, action, target_id, request_hash)
					VALUES (:c, :t, 'add_note', 'x', decode(repeat('00', 32), 'hex'))""")
				.param("c", customerA.getId())
				.param("t", badTicket)
				.update()).isInstanceOf(DataIntegrityViolationException.class);
		}
	}

	private IdempotencyKey key(Customer customer) {
		return new IdempotencyKey(customer.getId(), ticket, WriteAction.ADD_NOTE, ticket);
	}

	/** Test-only side effect: insert a note in the caller's transaction and return its id. */
	private Supplier<StoredResponse> addNote(Customer customer, String body) {
		return () -> {
			sideEffects.incrementAndGet();
			UUID id = jdbc.sql("INSERT INTO note (customer_id, ticket_id, body) VALUES (:c, :t, :b) RETURNING id")
				.param("c", customer.getId())
				.param("t", ticket)
				.param("b", body)
				.query(UUID.class)
				.single();
			return new StoredResponse(201, "{\"noteId\":\"" + id + "\"}");
		};
	}

	/** Holds the transaction open so concurrent duplicates really overlap. */
	private static Supplier<StoredResponse> slow(Supplier<StoredResponse> inner) {
		return () -> {
			try {
				Thread.sleep(300);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return inner.get();
		};
	}

	private long notesFor(Customer customer) {
		return jdbc.sql("SELECT count(*) FROM note WHERE customer_id = :c AND ticket_id = :t")
			.param("c", customer.getId())
			.param("t", ticket)
			.query(Long.class)
			.single();
	}

	private long keyRowsFor(Customer customer) {
		return jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE customer_id = :c")
			.param("c", customer.getId())
			.query(Long.class)
			.single();
	}

	private Integer storedStatus(Customer customer) {
		return jdbc.sql("SELECT response_status FROM idempotency_keys WHERE customer_id = :c AND ticket_id = :t")
			.param("c", customer.getId())
			.param("t", ticket)
			.query(Integer.class)
			.single();
	}
}
