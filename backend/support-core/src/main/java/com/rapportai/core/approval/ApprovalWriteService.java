package com.rapportai.core.approval;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.rapportai.core.common.ConflictException;
import com.rapportai.core.common.NotFoundException;
import com.rapportai.core.common.UnprocessableException;
import com.rapportai.core.idempotency.CanonicalJson;
import com.rapportai.core.idempotency.IdempotencyKey;
import com.rapportai.core.idempotency.IdempotencyService;
import com.rapportai.core.idempotency.IdempotentResult;
import com.rapportai.core.idempotency.StoredResponse;
import com.rapportai.core.idempotency.WriteAction;

import tools.jackson.databind.ObjectMapper;

/**
 * request_approval: one approval per customer, ticket and target (key = ticket + request_approval +
 * target). Creating one changes no money or plan; a later write must present it.
 */
@Service
public class ApprovalWriteService {

	/** How long a person has to decide. Checked when someone acts on the approval, not by a job. */
	public static final Duration TIME_TO_DECIDE = Duration.ofHours(72);

	/** What is hashed: the validated params plus the key fields. reason and policy are left out. */
	record ApprovalIdentity(String ticketId, String action, String targetId, ApprovalParams params) {
	}

	/** status reports EXPIRED for an undecided row past its expiry; reads never change the row. */
	private static final String COLUMNS = """
			id, ticket_id, action, target_id, params::text,
			CASE WHEN status = 'PENDING' AND expires_at <= now() THEN 'EXPIRED' ELSE status END,
			reason, policy, decided_by, decided_at, decision_note, expires_at, created_at""";

	private final JdbcClient jdbc;

	private final IdempotencyService idempotency;

	private final ObjectMapper mapper;

	public ApprovalWriteService(JdbcClient jdbc, IdempotencyService idempotency, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.idempotency = idempotency;
		this.mapper = mapper;
	}

	@Transactional
	public IdempotentResult request(UUID customerId, ApprovalRequest request) {
		// Shape first (422), then ownership (404), then the key: nothing is stored for a bad request.
		var params = ApprovalParams.parse(request.action(), request.params());
		if (!params.target().toString().equalsIgnoreCase(request.targetId())) {
			throw new UnprocessableException("targetId must equal the order, subscription or plan change in params");
		}
		requireOwned("SELECT EXISTS (SELECT 1 FROM ticket WHERE id = :id AND customer_id = :customer)",
				request.ticketId(), customerId, "Ticket not found.");
		switch (params) {
			case ApprovalParams.Refund refund -> requireOwned(
					"SELECT EXISTS (SELECT 1 FROM customer_order WHERE id = :id AND customer_id = :customer)",
					refund.orderId(), customerId, "Order not found.");
			case ApprovalParams.PlanChange change -> requireOwned(
					"SELECT EXISTS (SELECT 1 FROM subscription WHERE id = :id AND customer_id = :customer)",
					change.subscriptionId(), customerId, "Subscription not found.");
			case ApprovalParams.PlanChangeCancel cancel -> requireOwned(
					"SELECT EXISTS (SELECT 1 FROM plan_change WHERE id = :id AND customer_id = :customer)",
					cancel.planChangeId(), customerId, "Plan change not found.");
		}

		var target = params.target().toString();
		var key = new IdempotencyKey(customerId, request.ticketId(), WriteAction.REQUEST_APPROVAL, target);
		var identity = new ApprovalIdentity(request.ticketId(), request.action(), target, params);
		return idempotency.execute(key, identity,
				() -> insert(customerId, request, identity, CanonicalJson.sha256(mapper, identity)));
	}

	/**
	 * A person approves or rejects. Only a PENDING row inside its expiry changes. The same decision
	 * again returns the stored result (200); a different one is 409. A PENDING row past expires_at is
	 * marked EXPIRED, and that change is kept although the response is 409.
	 */
	@Transactional(noRollbackFor = ConflictException.class)
	public ApprovalResponse decide(UUID approvalId, Decision decision, String approverId, String note) {
		var decided = jdbc.sql("""
				UPDATE approval SET status = :status, decided_by = :by, decided_at = now(), decision_note = :note
				WHERE id = :id AND status = 'PENDING' AND expires_at > now()
				RETURNING""" + " " + COLUMNS) // a text block drops the trailing space
			.param("status", decision.status())
			.param("by", approverId)
			.param("note", note)
			.param("id", approvalId)
			.query(this::toResponse)
			.optional();
		if (decided.isPresent()) {
			return decided.get();
		}

		// Not changed: decided already, expired, or unknown. A concurrent decider has committed by now.
		var current = jdbc.sql("SELECT " + COLUMNS + " FROM approval WHERE id = :id")
			.param("id", approvalId)
			.query(this::toResponse)
			.optional()
			.orElseThrow(() -> new NotFoundException("Approval not found."));
		if (current.status().equals("EXPIRED")) {
			jdbc.sql("UPDATE approval SET status = 'EXPIRED' WHERE id = :id AND status = 'PENDING'")
				.param("id", approvalId)
				.update();
			throw new ConflictException("The approval expired before a decision was made.");
		}
		if (current.status().equals(decision.status())) {
			return current; // the stored decision, whoever repeats it
		}
		throw new ConflictException("The approval is already " + current.status() + ".");
	}

	/**
	 * The request_hash an issue_refund approval stores, rebuilt from a refund's ticket, order and
	 * amount with the same recipe as request(). A refund must match it exactly.
	 */
	public byte[] refundHash(String ticketId, UUID orderId, long amountCents) {
		var params = new ApprovalParams.Refund(orderId, amountCents);
		return CanonicalJson.sha256(mapper,
				new ApprovalIdentity(ticketId, "issue_refund", params.target().toString(), params));
	}

	/**
	 * The request_hash a change_plan approval stores, rebuilt from a plan change's ticket, subscription
	 * and plan code with the same recipe as request(). A plan change must match it exactly.
	 */
	public byte[] planChangeHash(String ticketId, UUID subscriptionId, String planCode) {
		var params = new ApprovalParams.PlanChange(subscriptionId, planCode);
		return CanonicalJson.sha256(mapper,
				new ApprovalIdentity(ticketId, "change_plan", params.target().toString(), params));
	}

	/**
	 * The request_hash a cancel_plan_change approval stores, rebuilt from the cancel's ticket and plan
	 * change with the same recipe as request(). A cancel must match it exactly.
	 */
	public byte[] planChangeCancelHash(String ticketId, UUID planChangeId) {
		var params = new ApprovalParams.PlanChangeCancel(planChangeId);
		return CanonicalJson.sha256(mapper,
				new ApprovalIdentity(ticketId, "cancel_plan_change", params.target().toString(), params));
	}

	@Transactional(readOnly = true)
	public ApprovalResponse get(UUID customerId, UUID approvalId) {
		return jdbc.sql("SELECT " + COLUMNS + " FROM approval WHERE id = :id AND customer_id = :customer")
			.param("id", approvalId)
			.param("customer", customerId)
			.query(this::toResponse)
			.optional()
			.orElseThrow(() -> new NotFoundException("Approval not found.")); // missing and foreign alike
	}

	/** The partial unique index: one PENDING or APPROVED approval per customer, ticket, action, target. */
	private static final String ONE_OPEN_INDEX = "approval_one_open_idx";

	private StoredResponse insert(UUID customerId, ApprovalRequest request, ApprovalIdentity identity, byte[] hash) {
		try {
			return new StoredResponse(201, mapper.writeValueAsString(insertRow(customerId, request, identity, hash)));
		}
		catch (DuplicateKeyException ex) {
			// Unreachable through this endpoint (the same key replays first), but an open approval written
			// another way must still be a 409, not a 500. Throwing rolls back the key row too.
			String cause = String.valueOf(ex.getMostSpecificCause().getMessage());
			if (cause.contains(ONE_OPEN_INDEX)) {
				throw new ConflictException("An open approval already exists for this action and target.");
			}
			throw ex;
		}
	}

	private ApprovalResponse insertRow(UUID customerId, ApprovalRequest request, ApprovalIdentity identity,
			byte[] hash) {
		return jdbc.sql("""
				INSERT INTO approval (customer_id, ticket_id, action, target_id, params, request_hash, reason,
				                      policy, expires_at)
				VALUES (:customer, :ticket, :action, :target, CAST(:params AS jsonb), :hash, :reason, :policy,
				        now() + make_interval(secs => :ttl))
				RETURNING""" + " " + COLUMNS) // a text block drops the trailing space
			.param("customer", customerId)
			.param("ticket", identity.ticketId())
			.param("action", identity.action())
			.param("target", identity.targetId())
			.param("params", mapper.writeValueAsString(identity.params()))
			.param("hash", hash)
			.param("reason", request.reason())
			.param("policy", request.policy())
			.param("ttl", TIME_TO_DECIDE.toSeconds())
			.query(this::toResponse)
			.single();
	}

	private void requireOwned(String sql, Object id, UUID customerId, String notFound) {
		boolean owned = jdbc.sql(sql).param("id", id).param("customer", customerId).query(Boolean.class).single();
		if (!owned) {
			throw new NotFoundException(notFound); // missing and another customer's look the same
		}
	}

	private ApprovalResponse toResponse(ResultSet rs, int row) throws SQLException {
		return new ApprovalResponse(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
				mapper.readValue(rs.getString(5), Object.class), rs.getString(6), rs.getString(7), rs.getString(8),
				rs.getString(9), instant(rs, 10), rs.getString(11), instant(rs, 12), instant(rs, 13));
	}

	private static Instant instant(ResultSet rs, int column) throws SQLException {
		var value = rs.getObject(column, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}
}
