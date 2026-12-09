package com.rapportai.core.note;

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

/** add_note: one note per ticket, written at most once (key = ticket + add_note + ticket). */
@Service
public class NoteWriteService {

	private final JdbcClient jdbc;

	private final IdempotencyService idempotency;

	private final ObjectMapper mapper;

	public NoteWriteService(JdbcClient jdbc, IdempotencyService idempotency, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.idempotency = idempotency;
		this.mapper = mapper;
	}

	@Transactional
	public IdempotentResult addNote(UUID customerId, AddNoteRequest request) {
		// Ownership first, before any key row exists. Missing and foreign tickets get the same 404.
		boolean owned = jdbc.sql("SELECT EXISTS (SELECT 1 FROM ticket WHERE id = :ticket AND customer_id = :customer)")
			.param("ticket", request.ticketId())
			.param("customer", customerId)
			.query(Boolean.class)
			.single();
		if (!owned) {
			throw new NotFoundException("Ticket not found.");
		}

		var key = new IdempotencyKey(customerId, request.ticketId(), WriteAction.ADD_NOTE, request.ticketId());
		return idempotency.execute(key, request, () -> insertNote(customerId, request));
	}

	private StoredResponse insertNote(UUID customerId, AddNoteRequest request) {
		record Inserted(UUID id, OffsetDateTime createdAt) {
		}
		var inserted = jdbc.sql("""
				INSERT INTO note (customer_id, ticket_id, body) VALUES (:customer, :ticket, :body)
				RETURNING id, created_at""")
			.param("customer", customerId)
			.param("ticket", request.ticketId())
			.param("body", request.body())
			.query((rs, row) -> new Inserted(rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class)))
			.single();
		var response = new NoteResponse(inserted.id(), request.ticketId(), inserted.createdAt().toInstant());
		return new StoredResponse(201, mapper.writeValueAsString(response));
	}
}
