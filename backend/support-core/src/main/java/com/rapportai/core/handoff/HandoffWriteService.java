package com.rapportai.core.handoff;

import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.rapportai.core.common.NotFoundException;
import com.rapportai.core.idempotency.IdempotencyKey;
import com.rapportai.core.idempotency.IdempotencyService;
import com.rapportai.core.idempotency.IdempotentResult;
import com.rapportai.core.idempotency.StoredResponse;
import com.rapportai.core.idempotency.WriteAction;

import tools.jackson.databind.ObjectMapper;

/** escalate_to_human: one handoff per ticket (key = ticket + escalate_to_human + ticket). */
@Service
public class HandoffWriteService {

	/**
	 * What identifies the escalation: the ticket and the reason. The summary is model-written and
	 * changes every run, so it is left out of the hash: a re-run with the same reason replays.
	 */
	record HandoffIdentity(String ticketId, String reason) {
	}

	private final JdbcClient jdbc;

	private final IdempotencyService idempotency;

	private final ObjectMapper mapper;

	public HandoffWriteService(JdbcClient jdbc, IdempotencyService idempotency, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.idempotency = idempotency;
		this.mapper = mapper;
	}

	@Transactional
	public IdempotentResult escalate(UUID customerId, HandoffRequest request) {
		// Ownership first, before any key row exists. Missing and foreign tickets get the same 404.
		boolean owned = jdbc.sql("SELECT EXISTS (SELECT 1 FROM ticket WHERE id = :ticket AND customer_id = :customer)")
			.param("ticket", request.ticketId())
			.param("customer", customerId)
			.query(Boolean.class)
			.single();
		if (!owned) {
			throw new NotFoundException("Ticket not found.");
		}

		var key = new IdempotencyKey(customerId, request.ticketId(), WriteAction.ESCALATE_TO_HUMAN,
				request.ticketId());
		var identity = new HandoffIdentity(request.ticketId(), request.reason());
		return idempotency.execute(key, identity, () -> insertHandoff(customerId, request));
	}

	private StoredResponse insertHandoff(UUID customerId, HandoffRequest request) {
		record Inserted(UUID id, OffsetDateTime createdAt) {
		}
		var inserted = jdbc.sql("""
				INSERT INTO handoff (customer_id, ticket_id, reason, summary)
				VALUES (:customer, :ticket, :reason, :summary)
				RETURNING id, created_at""")
			.param("customer", customerId)
			.param("ticket", request.ticketId())
			.param("reason", request.reason())
			.param("summary", request.summary())
			.query((rs, row) -> new Inserted(rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class)))
			.single();
		var response = new HandoffResponse(inserted.id(), request.ticketId(), request.reason(),
				inserted.createdAt().toInstant());
		return new StoredResponse(201, mapper.writeValueAsString(response));
	}
}
