package com.rapportai.core.planchange;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies SCHEDULED plan changes (a downgrade or same-price change) once their effective_at has passed.
 * It changes the subscription's plan only: no order, no money, and the billing period does not move.
 *
 * One row per transaction. A row is claimed with FOR UPDATE SKIP LOCKED, so two runners never take the
 * same row and neither waits on the other; then the subscription is locked on its own (no join). The
 * idempotency guard is the state change itself: only a SCHEDULED row is claimed, and it leaves the
 * transaction APPLIED or SKIPPED. A row that fails rolls back alone, stays SCHEDULED for a later run,
 * and is not claimed again in the same run.
 */
@Service
public class ScheduledPlanChangeJob {

	/** Rows claimed per run at most; the rest wait for the next run. */
	static final int BATCH = 100;

	private static final Set<String> CHANGEABLE = Set.of("ACTIVE", "TRIALING"); // as the write path

	private static final Logger log = LoggerFactory.getLogger(ScheduledPlanChangeJob.class);

	/** What one run did, by plan-change id. */
	public record Run(List<UUID> applied, List<UUID> skipped, List<UUID> failed) {
	}

	private record Due(UUID id, UUID subscriptionId, UUID fromPlanId, UUID toPlanId) {
	}

	private record LockedSubscription(String status, UUID planId) {
	}

	private enum Outcome {

		APPLIED, SKIPPED

	}

	private final JdbcClient jdbc;

	private final TransactionTemplate transactions;

	private final Clock clock;

	public ScheduledPlanChangeJob(JdbcClient jdbc, PlatformTransactionManager transactionManager, Clock clock) {
		this.jdbc = jdbc;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
	}

	public Run runOnce() {
		var now = clock.instant(); // one "now" per run: what is due, and when it was applied
		var applied = new ArrayList<UUID>();
		var skipped = new ArrayList<UUID>();
		var failed = new ArrayList<UUID>();
		for (int i = 0; i < BATCH; i++) {
			var claimed = new AtomicReference<UUID>();
			try {
				var outcome = transactions.execute(tx -> applyOne(now, failed, claimed));
				if (outcome == null || outcome.isEmpty()) {
					break; // nothing (else) is due
				}
				(outcome.get() == Outcome.APPLIED ? applied : skipped).add(claimed.get());
			}
			catch (RuntimeException e) {
				if (claimed.get() == null) { // the claim itself failed: the database is not usable now
					log.error("scheduled plan changes: run stopped: {}", e.getClass().getName());
					break;
				}
				failed.add(claimed.get()); // rolled back; not claimed again in this run
				log.error("plan change {} failed and stays scheduled: {}", claimed.get(), e.getClass().getName());
			}
		}
		return new Run(List.copyOf(applied), List.copyOf(skipped), List.copyOf(failed));
	}

	private Optional<Outcome> applyOne(Instant now, List<UUID> failed, AtomicReference<UUID> claimed) {
		// 1. Claim one due row. SKIP LOCKED: a row another runner holds is passed over, not waited on.
		var due = jdbc.sql("""
				SELECT id, subscription_id, from_plan_id, to_plan_id FROM plan_change
				WHERE status = 'SCHEDULED' AND effective_at <= :now %s
				ORDER BY effective_at, id
				LIMIT 1
				FOR UPDATE SKIP LOCKED""".formatted(failed.isEmpty() ? "" : "AND id NOT IN (:failed)"))
			.param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
			.params(failed.isEmpty() ? Map.<String, Object>of() : Map.<String, Object>of("failed", failed))
			.query((rs, row) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
					rs.getObject(3, UUID.class), rs.getObject(4, UUID.class)))
			.optional();
		if (due.isEmpty()) {
			return Optional.empty();
		}
		var change = due.get();
		claimed.set(change.id());

		// 2. Lock the subscription on its own; the write path locks it the same way.
		var subscription = jdbc.sql("SELECT status, plan_id FROM subscription WHERE id = :id FOR UPDATE")
			.param("id", change.subscriptionId())
			.query((rs, row) -> new LockedSubscription(rs.getString(1), rs.getObject(2, UUID.class)))
			.single();

		// 3. A change that can no longer be applied is closed, not retried forever.
		if (!CHANGEABLE.contains(subscription.status())) {
			return Optional.of(skip(change, "subscription_not_changeable"));
		}
		if (!subscription.planId().equals(change.fromPlanId())) {
			return Optional.of(skip(change, "plan_changed"));
		}

		// 4. Apply: the plan only. Both updates commit together or not at all.
		jdbc.sql("UPDATE subscription SET plan_id = :plan WHERE id = :id")
			.param("plan", change.toPlanId())
			.param("id", change.subscriptionId())
			.update();
		int marked = jdbc.sql("""
				UPDATE plan_change SET status = 'APPLIED', applied_at = :now
				WHERE id = :id AND status = 'SCHEDULED'""")
			.param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
			.param("id", change.id())
			.update();
		requireOneRow(marked, change.id());
		log.info("plan change {} applied to subscription {}", change.id(), change.subscriptionId());
		return Optional.of(Outcome.APPLIED);
	}

	private Outcome skip(Due change, String reason) {
		int marked = jdbc.sql("""
				UPDATE plan_change SET status = 'SKIPPED', skip_reason = :reason
				WHERE id = :id AND status = 'SCHEDULED'""")
			.param("reason", reason)
			.param("id", change.id())
			.update();
		requireOneRow(marked, change.id());
		log.info("plan change {} skipped: {}", change.id(), reason);
		return Outcome.SKIPPED;
	}

	/** The row is locked and was SCHEDULED; anything else means the guard did not hold: roll back. */
	private static void requireOneRow(int updated, UUID id) {
		if (updated != 1) {
			throw new IllegalStateException("plan change " + id + " was not SCHEDULED when updated");
		}
	}
}
