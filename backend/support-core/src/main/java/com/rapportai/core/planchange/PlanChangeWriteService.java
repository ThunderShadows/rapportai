package com.rapportai.core.planchange;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.rapportai.core.approval.ApprovalParams;
import com.rapportai.core.approval.ApprovalWriteService;
import com.rapportai.core.common.ConflictException;
import com.rapportai.core.common.NotFoundException;
import com.rapportai.core.common.UnprocessableException;
import com.rapportai.core.idempotency.IdempotencyKey;
import com.rapportai.core.idempotency.IdempotencyService;
import com.rapportai.core.idempotency.IdempotentResult;
import com.rapportai.core.idempotency.StoredResponse;
import com.rapportai.core.idempotency.WriteAction;
import com.rapportai.core.plan.Plan.BillingInterval;

import tools.jackson.databind.ObjectMapper;

/**
 * change_plan (approval always required in Phase A): carries out one APPROVED, unexpired approval
 * exactly once. Key = ticket + change_plan + approval id, so each approval is one change
 * (plan_change_one_per_approval backs it).
 *
 * support-core decides the direction from its own plan prices. An upgrade is applied at once and
 * charged the prorated difference as a PAID order; a downgrade or same-price change is SCHEDULED for
 * current_period_end and the plan stays as it is.
 *
 * Locks are always taken in the same order, approval then subscription. The subscription lock
 * serializes different approvals for the same subscription, so two of them cannot both apply.
 */
@Service
public class PlanChangeWriteService {

	private static final Set<String> CHANGEABLE = Set.of("ACTIVE", "TRIALING");

	/** What is hashed for the idempotency key: the whole request, with the plan code validated. */
	record PlanChangeIdentity(String ticketId, UUID approvalId, UUID subscriptionId, String planCode) {
	}

	private record PlanRow(UUID id, String code, String name, long priceCents, String currency, String interval) {
	}

	private record LockedApproval(String ticketId, String status, boolean expired, byte[] hash) {
	}

	private record LockedSubscription(String status, Instant periodEnd, UUID planId) {
	}

	private final JdbcClient jdbc;

	private final IdempotencyService idempotency;

	private final ApprovalWriteService approvals;

	private final ObjectMapper mapper;

	private final Clock clock;

	public PlanChangeWriteService(JdbcClient jdbc, IdempotencyService idempotency, ApprovalWriteService approvals,
			ObjectMapper mapper, Clock clock) {
		this.jdbc = jdbc;
		this.idempotency = idempotency;
		this.approvals = approvals;
		this.mapper = mapper;
		this.clock = clock;
	}

	/**
	 * Plain @Transactional: every 404 and 409 rolls back the key row, the plan change, the order, the
	 * subscription's plan and the approval status together. Nothing on this path is kept on an error.
	 */
	@Transactional
	public IdempotentResult change(UUID customerId, PlanChangeRequest request) {
		// Shape (422), then ownership (404), then the key: nothing is stored for a bad request.
		String planCode = ApprovalParams.planCode(request.planCode());
		var plan = plan(planCode);
		requireOwned("SELECT EXISTS (SELECT 1 FROM ticket WHERE id = :id AND customer_id = :customer)",
				request.ticketId(), customerId, "Ticket not found.");
		requireOwned("SELECT EXISTS (SELECT 1 FROM subscription WHERE id = :id AND customer_id = :customer)",
				request.subscriptionId(), customerId, "Subscription not found.");

		// With an approval, one approval is one change. Without one (a downgrade or same-price change),
		// the key is the ticket and the subscription; the hash still covers approvalId (null).
		var target = request.approvalId() != null ? request.approvalId().toString()
				: request.subscriptionId().toString();
		var key = new IdempotencyKey(customerId, request.ticketId(), WriteAction.CHANGE_PLAN, target);
		var identity = new PlanChangeIdentity(request.ticketId(), request.approvalId(), request.subscriptionId(),
				planCode);
		return idempotency.execute(key, identity, () -> carryOut(customerId, identity, plan));
	}

	private StoredResponse carryOut(UUID customerId, PlanChangeIdentity change, PlanRow target) {
		if (change.approvalId() != null) {
			requireApproved(customerId, change);
		}
		return applyOrSchedule(customerId, change, target);
	}

	/** Steps 1 and 2 of the approval path: locked, approved, unexpired, and exactly what was approved. */
	private void requireApproved(UUID customerId, PlanChangeIdentity change) {
		// 1. Lock the approval. Another customer's, another ticket's, or not a plan change: 404.
		var approval = jdbc.sql("""
				SELECT ticket_id, status, expires_at <= now(), request_hash FROM approval
				WHERE id = :id AND customer_id = :customer AND action = 'change_plan'
				FOR UPDATE""")
			.param("id", change.approvalId())
			.param("customer", customerId)
			.query((rs, row) -> new LockedApproval(rs.getString(1), rs.getString(2), rs.getBoolean(3),
					rs.getBytes(4)))
			.optional()
			.filter(found -> found.ticketId().equals(change.ticketId()))
			.orElseThrow(() -> new NotFoundException("Approval not found."));
		if (!"APPROVED".equals(approval.status()) || approval.expired()) {
			throw new ConflictException("Only an approved approval inside its expiry can be carried out.");
		}
		// 2. Exactly what was approved: the approval's hash covers ticket, subscription and plan code.
		byte[] expected = approvals.planChangeHash(change.ticketId(), change.subscriptionId(), change.planCode());
		if (!MessageDigest.isEqual(approval.hash(), expected)) {
			throw new ConflictException("The plan change does not match what was approved.");
		}
	}

	private StoredResponse applyOrSchedule(UUID customerId, PlanChangeIdentity change, PlanRow target) {
		// 3. Lock the subscription on its own, then read its plan by id. A join under FOR UPDATE would,
		// after waiting, re-check the new plan_id against the old plan row and silently return no row.
		var subscription = jdbc.sql("""
				SELECT status, current_period_end, plan_id FROM subscription
				WHERE id = :id AND customer_id = :customer
				FOR UPDATE""")
			.param("id", change.subscriptionId())
			.param("customer", customerId)
			.query((rs, row) -> new LockedSubscription(rs.getString(1),
					rs.getObject(2, OffsetDateTime.class).toInstant(), rs.getObject(3, UUID.class)))
			.single();
		var current = jdbc.sql("SELECT id, code, name, price_cents, currency, billing_interval FROM plan WHERE id = :id")
			.param("id", subscription.planId())
			.query(PlanChangeWriteService::planRow)
			.single();
		if (!CHANGEABLE.contains(subscription.status())) {
			throw new ConflictException("The subscription cannot change plan in its current status.");
		}
		if (current.id().equals(target.id())) {
			throw new ConflictException("The subscription is already on that plan.");
		}
		boolean scheduled = jdbc.sql("""
				SELECT EXISTS (SELECT 1 FROM plan_change WHERE subscription_id = :id AND status = 'SCHEDULED')""")
			.param("id", change.subscriptionId())
			.query(Boolean.class)
			.single();
		if (scheduled) {
			throw new ConflictException("The subscription already has a plan change scheduled.");
		}
		if (!current.currency().equals(target.currency()) || !current.interval().equals(target.interval())) {
			throw new ConflictException("Plans with a different currency or billing interval cannot be changed to.");
		}
		var now = clock.instant();
		if (!now.isBefore(subscription.periodEnd())) {
			throw new ConflictException("The subscription is not inside its current billing period.");
		}

		// 4. Direction from support-core's own prices, then the side effects.
		String direction = target.priceCents() > current.priceCents() ? "UPGRADE"
				: target.priceCents() < current.priceCents() ? "DOWNGRADE" : "SAME_PRICE";
		if (change.approvalId() == null && direction.equals("UPGRADE")) {
			throw new ConflictException("An upgrade needs an approval."); // rolls back the key row too
		}
		long proration = 0;
		UUID orderId = null;
		Instant effectiveAt = subscription.periodEnd();
		String status = "SCHEDULED";
		if (direction.equals("UPGRADE")) {
			proration = Proration.cents(target.priceCents() - current.priceCents(), now, subscription.periodEnd(),
					BillingInterval.valueOf(current.interval()));
			if (proration > 0) { // nothing to charge, no order
				orderId = jdbc.sql("""
						INSERT INTO customer_order (customer_id, subscription_id, amount_cents, currency, status)
						VALUES (:customer, :subscription, :amount, :currency, 'PAID')
						RETURNING id""")
					.param("customer", customerId)
					.param("subscription", change.subscriptionId())
					.param("amount", proration)
					.param("currency", target.currency())
					.query(UUID.class)
					.single();
			}
			jdbc.sql("UPDATE subscription SET plan_id = :plan WHERE id = :id")
				.param("plan", target.id())
				.param("id", change.subscriptionId())
				.update();
			effectiveAt = now;
			status = "APPLIED";
		}
		final long charged = proration;
		final UUID order = orderId;
		final String finalStatus = status;
		final Instant effective = effectiveAt;
		var created = jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, order_id, ticket_id, approval_id, applied_at)
				VALUES (:customer, :subscription, :from, :to, :direction, :status, :effective, :proration, :order,
				    :ticket, :approval, :applied)
				RETURNING id, created_at""")
			.param("customer", customerId)
			.param("subscription", change.subscriptionId())
			.param("from", current.id())
			.param("to", target.id())
			.param("direction", direction)
			.param("status", status)
			.param("effective", OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC))
			.param("proration", proration)
			.param("order", orderId)
			.param("ticket", change.ticketId())
			.param("approval", change.approvalId())
			// An upgrade takes effect now; a scheduled change gets applied_at when the job applies it.
			.param("applied", status.equals("APPLIED") ? OffsetDateTime.ofInstant(now, ZoneOffset.UTC) : null)
			.query((rs, row) -> new PlanChangeResponse(rs.getObject(1, UUID.class), change.ticketId(),
					change.approvalId(), change.subscriptionId(), current.code(), target.code(), target.name(), direction,
					finalStatus, effective, charged, order, rs.getObject(2, OffsetDateTime.class).toInstant()))
			.single();
		if (change.approvalId() != null) {
			int executed = jdbc
				.sql("UPDATE approval SET status = 'EXECUTED' WHERE id = :id AND status = 'APPROVED'")
				.param("id", change.approvalId())
				.update();
			if (executed != 1) {
				throw new IllegalStateException("The locked approval changed"); // unreachable; rolls back
			}
		}
		return new StoredResponse(201, mapper.writeValueAsString(created));
	}

	private PlanRow plan(String code) {
		return jdbc.sql("SELECT id, code, name, price_cents, currency, billing_interval FROM plan WHERE code = :code")
			.param("code", code)
			.query(PlanChangeWriteService::planRow)
			.optional()
			.orElseThrow(() -> new UnprocessableException("planCode is not a known plan"));
	}

	private static PlanRow planRow(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
		return new PlanRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getLong(4),
				rs.getString(5), rs.getString(6));
	}

	private void requireOwned(String sql, Object id, UUID customerId, String notFound) {
		boolean owned = jdbc.sql(sql).param("id", id).param("customer", customerId).query(Boolean.class).single();
		if (!owned) {
			throw new NotFoundException(notFound); // missing and another customer's look the same
		}
	}
}
