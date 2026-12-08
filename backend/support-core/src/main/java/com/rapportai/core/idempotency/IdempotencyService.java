package com.rapportai.core.idempotency;

import java.security.MessageDigest;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.ObjectMapper;

/**
 * Runs a write at most once per idempotency key, in one transaction with the key row.
 *
 * Same key + same request -> the stored response is replayed and the side effect does not run.
 * Same key + different request -> IdempotencyConflictException, no side effect.
 * If the side effect throws (validation, a target that isn't the customer's), everything rolls
 * back, including the key row, so a corrected retry runs normally.
 */
@Service
public class IdempotencyService {

	private static final String WHERE_KEY = """
			WHERE customer_id = :customer AND ticket_id = :ticket AND action = :action AND target_id = :target""";

	private final JdbcClient jdbc;

	private final ObjectMapper mapper;

	public IdempotencyService(JdbcClient jdbc, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.mapper = mapper;
	}

	@Transactional
	public IdempotentResult execute(IdempotencyKey key, Object request, Supplier<StoredResponse> sideEffect) {
		byte[] hash = CanonicalJson.sha256(mapper, request); // rejects floats before any row exists

		// Insert first (I5). A concurrent duplicate blocks on the primary key until this transaction
		// commits (it then conflicts and replays) or rolls back (it then inserts and runs).
		int inserted = jdbc.sql("""
				INSERT INTO idempotency_keys (customer_id, ticket_id, action, target_id, request_hash)
				VALUES (:customer, :ticket, :action, :target, :hash)
				ON CONFLICT ON CONSTRAINT idempotency_keys_pkey DO NOTHING""")
			.params(params(key))
			.param("hash", hash)
			.update();
		if (inserted == 0) {
			return replay(key, hash);
		}

		StoredResponse response = sideEffect.get();
		if (response == null) {
			throw new IllegalStateException("A write must return a response to store"); // rolls back
		}
		String body = jdbc.sql("UPDATE idempotency_keys SET response_status = :status, "
				+ "response_body = CAST(:body AS jsonb) " + WHERE_KEY + " RETURNING response_body::text")
			.params(params(key))
			.param("status", response.status())
			.param("body", response.body())
			.query(String.class)
			.single();
		// The body is returned as Postgres stores it, so the first response and every replay match.
		return new IdempotentResult(response.status(), body, false);
	}

	private IdempotentResult replay(IdempotencyKey key, byte[] hash) {
		record Stored(byte[] hash, Integer status, String body) {
		}
		var stored = jdbc.sql("SELECT request_hash, response_status, response_body::text FROM idempotency_keys "
				+ WHERE_KEY)
			.params(params(key))
			.query((rs, row) -> new Stored(rs.getBytes(1), (Integer) rs.getObject(2), rs.getString(3)))
			.single();
		if (!MessageDigest.isEqual(stored.hash(), hash)) {
			throw new IdempotencyConflictException(
					"Idempotency key reused with a different request for " + key.action().wireName() + ".");
		}
		if (stored.status() == null) {
			// Cannot happen for a committed row (filled in the same transaction); fail closed anyway.
			throw new IllegalStateException("Stored idempotency response is incomplete");
		}
		return new IdempotentResult(stored.status(), stored.body(), true);
	}

	private static Map<String, Object> params(IdempotencyKey key) {
		return Map.of("customer", key.customerId(), "ticket", key.ticketId(), "action", key.action().wireName(),
				"target", key.targetId());
	}
}
