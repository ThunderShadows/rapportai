package com.rapportai.core.billing;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.rapportai.core.billing.PaymentGateway.Charge;

/**
 * Renews ACTIVE subscriptions whose period has ended: charges the plan's full price and moves
 * current_period_end one interval (UTC calendar). A declined charge leaves the period where it is and
 * makes the subscription PAST_DUE; the job does not retry it.
 *
 * One subscription and one period per transaction. The subscription row is claimed with FOR UPDATE SKIP
 * LOCKED, the same row the plan change write path and job lock, so two runners never charge the same
 * period. A subscription with a due SCHEDULED plan change is not claimed: that change is applied first
 * (by the plan change job), so the renewal is charged at the new plan's price. The period moves with a
 * compare-and-set on the old end, and UNIQUE (subscription_id, period_end) backs both guards up. A
 * subscription that fails rolls back alone and is not claimed again in the same run.
 */
@Service
public class SubscriptionRenewalJob {

	/** Periods renewed per run at most; the rest wait for the next run. */
	static final int BATCH = 100;

	private static final Logger log = LoggerFactory.getLogger(SubscriptionRenewalJob.class);

	/** What one run did, by subscription id (a subscription behind by several periods repeats). */
	public record Run(List<UUID> renewed, List<UUID> declined, List<UUID> failed) {
	}

	private record Due(UUID id, UUID customerId, UUID planId, Instant periodEnd) {
	}

	private record PlanTerms(long priceCents, String currency, String interval) {
	}

	private enum Outcome {

		RENEWED, DECLINED

	}

	private final JdbcClient jdbc;

	private final TransactionTemplate transactions;

	private final Clock clock;

	private final PaymentGateway gateway;

	public SubscriptionRenewalJob(JdbcClient jdbc, PlatformTransactionManager transactionManager, Clock clock,
			PaymentGateway gateway) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
		this.gateway = gateway;
	}

	public Run runOnce() {
		var now = clock.instant(); // one "now" per run
		var renewed = new ArrayList<UUID>();
		var declined = new ArrayList<UUID>();
		var failed = new ArrayList<UUID>();
		for (int i = 0; i < BATCH; i++) {
			var claimed = new AtomicReference<UUID>();
			try {
				var outcome = transactions.execute(tx -> renewOne(now, failed, claimed));
				if (outcome == null || outcome.isEmpty()) {
					break; // nothing (else) is due
				}
				(outcome.get() == Outcome.RENEWED ? renewed : declined).add(claimed.get());
			}
			catch (RuntimeException e) {
				if (claimed.get() == null) { // the claim itself failed: the database is not usable now
					log.error("subscription renewals: run stopped: {}", e.getClass().getName());
					break;
				}
				failed.add(claimed.get()); // rolled back; not claimed again in this run
				log.error("renewal of subscription {} failed, nothing changed: {}", claimed.get(),
						e.getClass().getName());
			}
		}
		return new Run(List.copyOf(renewed), List.copyOf(declined), List.copyOf(failed));
	}

	private Optional<Outcome> renewOne(Instant now, List<UUID> failed, AtomicReference<UUID> claimed) {
		// 1. Claim one due subscription. SKIP LOCKED: a row another runner holds is passed over.
		var due = jdbc.sql("""
				SELECT s.id, s.customer_id, s.plan_id, s.current_period_end FROM subscription s
				WHERE s.status = 'ACTIVE' AND s.current_period_end <= :now
				  AND NOT EXISTS (SELECT 1 FROM plan_change pc
				                  WHERE pc.subscription_id = s.id AND pc.status = 'SCHEDULED'
				                    AND pc.effective_at <= :now) %s
				ORDER BY s.current_period_end, s.id
				LIMIT 1
				FOR UPDATE OF s SKIP LOCKED""".formatted(failed.isEmpty() ? "" : "AND s.id NOT IN (:failed)"))
			.param("now", utc(now))
			.params(failed.isEmpty() ? Map.<String, Object>of() : Map.<String, Object>of("failed", failed))
			.query((rs, row) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
					rs.getObject(3, UUID.class), rs.getObject(4, OffsetDateTime.class).toInstant()))
			.optional();
		if (due.isEmpty()) {
			return Optional.empty();
		}
		var sub = due.get();
		claimed.set(sub.id());

		// 2. The price and interval of the plan the subscription is on now.
		var plan = jdbc.sql("SELECT price_cents, currency, billing_interval FROM plan WHERE id = :id")
			.param("id", sub.planId())
			.query((rs, row) -> new PlanTerms(rs.getLong(1), rs.getString(2), rs.getString(3)))
			.single();
		var end = sub.periodEnd().atOffset(ZoneOffset.UTC);
		var next = (plan.interval().equals("YEAR") ? end.plusYears(1) : end.plusMonths(1)).toInstant();
		var renewalId = UUID.randomUUID();

		// 3. Charge. A free plan is renewed without a charge or an order.
		var charge = plan.priceCents() == 0 ? Charge.PAID
				: gateway.charge(renewalId, sub.customerId(), plan.priceCents(), plan.currency());
		var paid = charge == Charge.PAID;
		UUID orderId = plan.priceCents() == 0 ? null : insertOrder(sub, plan, paid ? "PAID" : "FAILED");
		jdbc.sql("""
				INSERT INTO renewal (id, customer_id, subscription_id, plan_id, period_end, new_period_end,
				    amount_cents, currency, status, order_id)
				VALUES (:id, :customer, :subscription, :plan, :end, :next, :amount, :currency, :status, :order)""")
			.param("id", renewalId)
			.param("customer", sub.customerId())
			.param("subscription", sub.id())
			.param("plan", sub.planId())
			.param("end", utc(sub.periodEnd()))
			.param("next", utc(next))
			.param("amount", plan.priceCents())
			.param("currency", plan.currency())
			.param("status", paid ? "PAID" : "FAILED")
			.param("order", orderId)
			.update();

		// 4. Paid: the period moves, only from the end that was claimed. Declined: PAST_DUE, period stays.
		int updated = paid ? jdbc.sql("""
				UPDATE subscription SET current_period_end = :next
				WHERE id = :id AND status = 'ACTIVE' AND current_period_end = :end""")
			.param("next", utc(next))
			.param("id", sub.id())
			.param("end", utc(sub.periodEnd()))
			.update()
				: jdbc.sql("UPDATE subscription SET status = 'PAST_DUE' WHERE id = :id AND status = 'ACTIVE'")
					.param("id", sub.id())
					.update();
		if (updated != 1) {
			throw new IllegalStateException("subscription " + sub.id() + " changed while it was being renewed");
		}
		log.info("subscription {} renewal {}: {} {} {}", sub.id(), renewalId, paid ? "paid" : "declined",
				plan.priceCents(), plan.currency());
		return Optional.of(paid ? Outcome.RENEWED : Outcome.DECLINED);
	}

	private UUID insertOrder(Due sub, PlanTerms plan, String status) {
		return jdbc.sql("""
				INSERT INTO customer_order (customer_id, subscription_id, amount_cents, currency, status)
				VALUES (:customer, :subscription, :amount, :currency, :status)
				RETURNING id""")
			.param("customer", sub.customerId())
			.param("subscription", sub.id())
			.param("amount", plan.priceCents())
			.param("currency", plan.currency())
			.param("status", status)
			.query(UUID.class)
			.single();
	}

	private static OffsetDateTime utc(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
