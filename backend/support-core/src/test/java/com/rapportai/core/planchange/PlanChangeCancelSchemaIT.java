package com.rapportai.core.planchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.plan.Plan;
import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.plan.PlanRepository;
import com.rapportai.core.subscription.Subscription;
import com.rapportai.core.subscription.SubscriptionRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;

/**
 * V15: what the database itself allows for a cancelled plan change, written straight through SQL. No
 * endpoint writes CANCELED yet; these constraints are the backstop for the one that will.
 */
@SpringBootTest
class PlanChangeCancelSchemaIT extends PostgresContainerSupport {

	private static final OffsetDateTime PERIOD_END = OffsetDateTime.of(2020, 3, 1, 0, 0, 0, 0, ZoneOffset.UTC);

	private static final OffsetDateTime NOW = OffsetDateTime.of(2020, 2, 15, 12, 0, 0, 0, ZoneOffset.UTC);

	@Autowired
	CustomerRepository customers;

	@Autowired
	PlanRepository plans;

	@Autowired
	SubscriptionRepository subscriptions;

	@Autowired
	JdbcClient jdbc;

	private Customer customer;

	private Customer other;

	private Plan pro;

	private Plan basic;

	private String ticket;

	@BeforeEach
	void seed() {
		var run = UUID.randomUUID();
		customer = customers.save(new Customer("cancel-" + run + "@example.com", "Cancel Customer"));
		other = customers.save(new Customer("cancel-other-" + run + "@example.com", "Other Customer"));
		pro = plans.save(new Plan("pro-" + run, "Pro", 4900, "USD", BillingInterval.MONTH));
		basic = plans.save(new Plan("basic-" + run, "Basic", 900, "USD", BillingInterval.MONTH));
		ticket = "T-CANCEL-" + run;
		insertTicket(ticket, customer);
	}

	// 1. A SCHEDULED row becomes CANCELED with both its time and the approval that allowed it.
	@Test
	void aScheduledChangeCanBeCanceledWithATimeAndAnApproval() {
		var change = scheduled(newSubscription());
		var approval = cancelApproval(change);

		int updated = cancel(change, NOW, approval);

		assertThat(updated).isEqualTo(1);
		assertThat(jdbc.sql("SELECT status FROM plan_change WHERE id = :id")
			.param("id", change)
			.query(String.class)
			.single()).isEqualTo("CANCELED");
	}

	// 2. CANCELED needs canceled_at, and needs the approval.
	@Test
	void aCanceledRowWithoutItsTimeOrItsApprovalIsRefused() {
		var change = scheduled(newSubscription());
		var approval = cancelApproval(change);

		assertThatThrownBy(() -> cancel(change, null, approval)).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_canceled_iff");
		assertThatThrownBy(() -> cancel(change, NOW, null)).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_canceled_iff");
	}

	// 3. ... and only CANCELED rows carry them: a SCHEDULED row with either set is refused.
	@Test
	void onlyACanceledRowCarriesACancelTimeOrApproval() {
		var change = scheduled(newSubscription());
		var approval = cancelApproval(change);

		assertThatThrownBy(() -> jdbc.sql("UPDATE plan_change SET canceled_at = :at WHERE id = :id")
			.param("at", NOW)
			.param("id", change)
			.update()).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_canceled_iff");
		assertThatThrownBy(() -> jdbc.sql("UPDATE plan_change SET cancel_approval_id = :a WHERE id = :id")
			.param("a", approval)
			.param("id", change)
			.update()).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_canceled_iff");
	}

	// 4. One approval cancels one change.
	@Test
	void oneApprovalCannotCancelTwoChanges() {
		var first = scheduled(newSubscription());
		var second = scheduled(newSubscription());
		var approval = cancelApproval(first);
		cancel(first, NOW, approval);

		assertThatThrownBy(() -> cancel(second, NOW, approval)).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_one_cancel_per_approval");
	}

	// 5. The approval must be the same customer's.
	@Test
	void anotherCustomersApprovalCannotCancelTheChange() {
		var change = scheduled(newSubscription());
		var foreignTicket = "T-OTHER-" + UUID.randomUUID();
		insertTicket(foreignTicket, other);
		var foreign = approval(other, foreignTicket, "cancel_plan_change", change.toString());

		assertThatThrownBy(() -> cancel(change, NOW, foreign)).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_cancel_approval_same_customer_fkey");
	}

	// 6. An upgrade is applied at once and can never become CANCELED (the V13 rule still holds).
	@Test
	void anUpgradeCanNeverBeCanceled() {
		var upgrade = insert(newSubscription(), basic, pro, "UPGRADE", "APPLIED", NOW);
		var approval = cancelApproval(upgrade);

		assertThatThrownBy(() -> jdbc.sql("""
				UPDATE plan_change SET status = 'CANCELED', applied_at = NULL, canceled_at = :at,
				    cancel_approval_id = :a WHERE id = :id""")
			.param("at", NOW)
			.param("a", approval)
			.param("id", upgrade)
			.update()).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("plan_change_upgrade_iff_applied");
	}

	// 7. A CANCELED row no longer holds the subscription's one SCHEDULED slot.
	@Test
	void afterACancelANewChangeCanBeScheduled() {
		var sub = newSubscription();
		var change = scheduled(sub);
		cancel(change, NOW, cancelApproval(change));

		var next = scheduled(sub);

		assertThat(next).isNotEqualTo(change);
	}

	// 8. Both action lists know cancel_plan_change, and still refuse anything unknown.
	@Test
	void approvalsAndIdempotencyKeysAcceptCancelPlanChange() {
		var change = scheduled(newSubscription());
		cancelApproval(change);
		insertKey("cancel_plan_change", change);

		assertThatThrownBy(() -> approval(customer, ticket, "made_up", change.toString()))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("approval_action_check");
		assertThatThrownBy(() -> insertKey("made_up", change)).isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("idempotency_keys_action_check");
	}

	// --- helpers ---

	private void insertTicket(String id, Customer owner) {
		jdbc.sql("INSERT INTO ticket (id, customer_id) VALUES (:t, :c)")
			.param("t", id)
			.param("c", owner.getId())
			.update();
	}

	private UUID newSubscription() {
		return subscriptions.save(new Subscription(customer, pro, Subscription.Status.ACTIVE, PERIOD_END.toInstant()))
			.getId();
	}

	private UUID scheduled(UUID subscription) {
		return insert(subscription, pro, basic, "DOWNGRADE", "SCHEDULED", null);
	}

	private UUID insert(UUID subscription, Plan from, Plan to, String direction, String status,
			OffsetDateTime appliedAt) {
		return jdbc.sql("""
				INSERT INTO plan_change (customer_id, subscription_id, from_plan_id, to_plan_id, direction, status,
				    effective_at, proration_cents, ticket_id, applied_at)
				VALUES (:c, :s, :from, :to, :direction, :status, :effective, 0, :t, :applied)
				RETURNING id""")
			.param("c", customer.getId())
			.param("s", subscription)
			.param("from", from.getId())
			.param("to", to.getId())
			.param("direction", direction)
			.param("status", status)
			.param("effective", PERIOD_END)
			.param("t", ticket)
			.param("applied", appliedAt)
			.query(UUID.class)
			.single();
	}

	private UUID cancelApproval(UUID change) {
		return approval(customer, ticket, "cancel_plan_change", change.toString());
	}

	/** An APPROVED approval written straight to the table. */
	private UUID approval(Customer owner, String ticketId, String action, String target) {
		return jdbc.sql("""
				INSERT INTO approval (customer_id, ticket_id, action, target_id, params, request_hash, status,
				                      reason, policy, decided_by, decided_at, expires_at)
				VALUES (:c, :t, :action, :target, '{}'::jsonb, sha256('x'::bytea), 'APPROVED',
				        'r', 'plan-change-policy', 'approver-1', now(), now() + interval '72 hours')
				RETURNING id""")
			.param("c", owner.getId())
			.param("t", ticketId)
			.param("action", action)
			.param("target", target)
			.query(UUID.class)
			.single();
	}

	private void insertKey(String action, UUID target) {
		jdbc.sql("""
				INSERT INTO idempotency_keys (customer_id, ticket_id, action, target_id, request_hash)
				VALUES (:c, :t, :action, :target, sha256('x'::bytea))""")
			.param("c", customer.getId())
			.param("t", ticket)
			.param("action", action)
			.param("target", target.toString())
			.update();
	}

	private int cancel(UUID change, OffsetDateTime at, UUID approval) {
		return jdbc.sql("""
				UPDATE plan_change SET status = 'CANCELED', canceled_at = :at, cancel_approval_id = :a
				WHERE id = :id""")
			.param("at", at)
			.param("a", approval)
			.param("id", change)
			.update();
	}
}
