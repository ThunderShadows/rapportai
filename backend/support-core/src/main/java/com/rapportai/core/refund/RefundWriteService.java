package com.rapportai.core.refund;

import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.rapportai.core.approval.ApprovalParams;
import com.rapportai.core.approval.ApprovalWriteService;
import com.rapportai.core.common.ConflictException;
import com.rapportai.core.common.NotFoundException;
import com.rapportai.core.idempotency.IdempotencyKey;
import com.rapportai.core.idempotency.IdempotencyService;
import com.rapportai.core.idempotency.IdempotentResult;
import com.rapportai.core.idempotency.StoredResponse;
import com.rapportai.core.idempotency.WriteAction;

import tools.jackson.databind.ObjectMapper;

/**
 * issue_refund: carries out one APPROVED, unexpired approval exactly once. Key = ticket + issue_refund +
 * approval id, so each approval is one refund (refund_one_per_approval backs it).
 *
 * Locks are always taken in the same order, approval then order, so two refunds cannot deadlock. The
 * order lock serializes different approvals for the same order, so together they cannot refund more
 * than was charged.
 */
@Service
public class RefundWriteService {

	private static final Set<String> REFUNDABLE = Set.of("PAID", "PARTIALLY_REFUNDED");

	/** What is hashed for the idempotency key: the whole request, with the amount as a validated long. */
	record RefundIdentity(String ticketId, UUID approvalId, UUID orderId, long amountCents) {
	}

	private record LockedApproval(String ticketId, String status, boolean expired, byte[] hash, String reason) {
	}

	private record LockedOrder(long amountCents, String status) {
	}

	private final JdbcClient jdbc;

	private final IdempotencyService idempotency;

	private final ApprovalWriteService approvals;

	private final ObjectMapper mapper;

	public RefundWriteService(JdbcClient jdbc, IdempotencyService idempotency, ApprovalWriteService approvals,
			ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.idempotency = idempotency;
		this.approvals = approvals;
		this.mapper = mapper;
	}

	/**
	 * Plain @Transactional: every 404 and 409 rolls back the key row, the refund, the order status and
	 * the approval status together. Nothing on this path is kept on an error.
	 */
	@Transactional
	public IdempotentResult refund(UUID customerId, RefundRequest request) {
		// Shape (422), then ownership (404), then the key: nothing is stored for a bad request.
		long amount = ApprovalParams.positiveCents(request.amountCents());
		requireOwned("SELECT EXISTS (SELECT 1 FROM ticket WHERE id = :id AND customer_id = :customer)",
				request.ticketId(), customerId, "Ticket not found.");
		requireOwned("SELECT EXISTS (SELECT 1 FROM customer_order WHERE id = :id AND customer_id = :customer)",
				request.orderId(), customerId, "Order not found.");

		var key = new IdempotencyKey(customerId, request.ticketId(), WriteAction.ISSUE_REFUND,
				request.approvalId().toString());
		var identity = new RefundIdentity(request.ticketId(), request.approvalId(), request.orderId(), amount);
		return idempotency.execute(key, identity, () -> carryOut(customerId, identity));
	}

	private StoredResponse carryOut(UUID customerId, RefundIdentity refund) {
		// 1. Lock the approval. Another customer's, another ticket's, or not a refund: 404.
		var approval = jdbc.sql("""
				SELECT ticket_id, status, expires_at <= now(), request_hash, reason FROM approval
				WHERE id = :id AND customer_id = :customer AND action = 'issue_refund'
				FOR UPDATE""")
			.param("id", refund.approvalId())
			.param("customer", customerId)
			.query((rs, row) -> new LockedApproval(rs.getString(1), rs.getString(2), rs.getBoolean(3),
					rs.getBytes(4), rs.getString(5)))
			.optional()
			.filter(found -> found.ticketId().equals(refund.ticketId()))
			.orElseThrow(() -> new NotFoundException("Approval not found."));
		if (!"APPROVED".equals(approval.status()) || approval.expired()) {
			throw new ConflictException("Only an approved approval inside its expiry can be carried out.");
		}
		// 2. Exactly what was approved: the approval's hash covers ticket, order and amount.
		byte[] expected = approvals.refundHash(refund.ticketId(), refund.orderId(), refund.amountCents());
		if (!MessageDigest.isEqual(approval.hash(), expected)) {
			throw new ConflictException("The refund does not match what was approved.");
		}

		// 3. Lock the order, then check what is left on it.
		var order = jdbc.sql("""
				SELECT amount_cents, status FROM customer_order
				WHERE id = :id AND customer_id = :customer
				FOR UPDATE""")
			.param("id", refund.orderId())
			.param("customer", customerId)
			.query((rs, row) -> new LockedOrder(rs.getLong(1), rs.getString(2)))
			.single();
		if (!REFUNDABLE.contains(order.status())) {
			throw new ConflictException("The order cannot be refunded in its current status.");
		}
		long refunded = jdbc.sql("""
				SELECT coalesce(sum(amount_cents), 0) FROM refund
				WHERE order_id = :id AND status = 'SUCCEEDED'""")
			.param("id", refund.orderId())
			.query(Long.class)
			.single();
		if (refund.amountCents() > order.amountCents() - refunded) {
			throw new ConflictException("The refund is more than what is left on the order.");
		}

		// 4. The side effects: refund row, order status, approval EXECUTED.
		var created = jdbc.sql("""
				INSERT INTO refund (customer_id, order_id, amount_cents, reason, status, ticket_id, approval_id)
				VALUES (:customer, :order, :amount, :reason, 'SUCCEEDED', :ticket, :approval)
				RETURNING id, created_at""")
			.param("customer", customerId)
			.param("order", refund.orderId())
			.param("amount", refund.amountCents())
			.param("reason", approval.reason())
			.param("ticket", refund.ticketId())
			.param("approval", refund.approvalId())
			.query((rs, row) -> new RefundResponse(rs.getObject(1, UUID.class), refund.ticketId(),
					refund.approvalId(), refund.orderId(), refund.amountCents(), "SUCCEEDED",
					rs.getObject(2, OffsetDateTime.class).toInstant()))
			.single();
		boolean full = refunded + refund.amountCents() == order.amountCents();
		jdbc.sql("UPDATE customer_order SET status = :status WHERE id = :id")
			.param("status", full ? "REFUNDED" : "PARTIALLY_REFUNDED")
			.param("id", refund.orderId())
			.update();
		int executed = jdbc.sql("UPDATE approval SET status = 'EXECUTED' WHERE id = :id AND status = 'APPROVED'")
			.param("id", refund.approvalId())
			.update();
		if (executed != 1) {
			throw new IllegalStateException("The locked approval changed"); // unreachable; rolls back
		}
		return new StoredResponse(201, mapper.writeValueAsString(created));
	}

	private void requireOwned(String sql, Object id, UUID customerId, String notFound) {
		boolean owned = jdbc.sql(sql).param("id", id).param("customer", customerId).query(Boolean.class).single();
		if (!owned) {
			throw new NotFoundException(notFound); // missing and another customer's look the same
		}
	}
}
