package com.rapportai.core.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.plan.Plan;
import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.plan.PlanRepository;
import com.rapportai.core.subscription.Subscription.Status;
import com.rapportai.core.testsupport.PostgresContainerSupport;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class SubscriptionRepositoryIT extends PostgresContainerSupport {

	@Autowired
	SubscriptionRepository subscriptions;

	@Autowired
	CustomerRepository customers;

	@Autowired
	PlanRepository plans;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	EntityManager em;

	@Test
	void savesSubscriptionLinkedToCustomerAndPlan() {
		var customer = customers.save(new Customer("grace@example.com", "Grace Hopper"));
		var plan = plans.save(new Plan("team-yearly", "Team", 49000, "USD", BillingInterval.YEAR));
		var periodEnd = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
		var saved = subscriptions.saveAndFlush(new Subscription(customer, plan, Status.ACTIVE, periodEnd));
		em.clear();

		var found = subscriptions.findById(saved.getId()).orElseThrow();

		assertThat(found.getStatus()).isEqualTo(Status.ACTIVE);
		assertThat(found.getCustomer().getId()).isEqualTo(customer.getId());
		assertThat(found.getPlan().getCode()).isEqualTo("team-yearly");
		assertThat(found.getCurrentPeriodEnd()).isEqualTo(periodEnd);
	}

	@Test
	void databaseRejectsUnknownStatus() {
		var customer = customers.saveAndFlush(new Customer("status@example.com", "Status Check"));
		var plan = plans.saveAndFlush(new Plan("basic-monthly", "Basic", 900, "USD", BillingInterval.MONTH));

		// Bypass the Java enum to prove the database itself enforces the allowed values.
		assertThatThrownBy(() -> jdbc.update(
				"insert into subscription (customer_id, plan_id, status, current_period_end) values (?, ?, 'PAUSED', now())",
				customer.getId(), plan.getId()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseRejectsSubscriptionForMissingCustomer() {
		var plan = plans.saveAndFlush(new Plan("solo-monthly", "Solo", 500, "USD", BillingInterval.MONTH));

		assertThatThrownBy(() -> jdbc.update(
				"insert into subscription (customer_id, plan_id, status, current_period_end) values (?, ?, 'ACTIVE', now())",
				UUID.randomUUID(), plan.getId()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}
}
