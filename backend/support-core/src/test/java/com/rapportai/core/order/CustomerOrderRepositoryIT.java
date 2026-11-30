package com.rapportai.core.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.order.CustomerOrder.Status;
import com.rapportai.core.plan.Plan;
import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.plan.PlanRepository;
import com.rapportai.core.subscription.Subscription;
import com.rapportai.core.subscription.SubscriptionRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class CustomerOrderRepositoryIT extends PostgresContainerSupport {

	@Autowired
	CustomerOrderRepository orders;

	@Autowired
	CustomerRepository customers;

	@Autowired
	PlanRepository plans;

	@Autowired
	SubscriptionRepository subscriptions;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	EntityManager em;

	@Test
	void savesOneOffOrderWithoutSubscription() {
		var customer = customers.save(new Customer("order@example.com", "Order Owner"));
		var saved = orders.saveAndFlush(new CustomerOrder(customer, null, 4900, "USD", Status.PAID));
		em.clear();

		var found = orders.findById(saved.getId()).orElseThrow();

		assertThat(found.getCustomer().getId()).isEqualTo(customer.getId());
		assertThat(found.getSubscription()).isNull();
		assertThat(found.getAmountCents()).isEqualTo(4900);
		assertThat(found.getStatus()).isEqualTo(Status.PAID);
	}

	@Test
	void databaseRejectsOrderWhoseCustomerDiffersFromTheSubscriptions() {
		var customerA = customers.save(new Customer("sub-a@example.com", "Tenant A"));
		var customerB = customers.save(new Customer("sub-b@example.com", "Tenant B"));
		var plan = plans.save(new Plan("cross-monthly", "Cross", 900, "USD", BillingInterval.MONTH));
		var subscriptionOfA = subscriptions.saveAndFlush(
				new Subscription(customerA, plan, Subscription.Status.ACTIVE, Instant.now()));

		// Order is linked to A's subscription but claims to belong to B: a cross-tenant link.
		assertThatThrownBy(() -> jdbc.update(
				"insert into customer_order (customer_id, subscription_id, amount_cents, currency, status) "
						+ "values (?, ?, 900, 'USD', 'PAID')",
				customerB.getId(), subscriptionOfA.getId()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseRejectsNegativeAmount() {
		var customer = customers.save(new Customer("negative@example.com", "Negative"));

		assertThatThrownBy(() -> orders.saveAndFlush(new CustomerOrder(customer, null, -100, "USD", Status.PAID)))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseRejectsUnknownStatus() {
		var customer = customers.saveAndFlush(new Customer("order-status@example.com", "Status"));

		assertThatThrownBy(() -> jdbc.update(
				"insert into customer_order (customer_id, amount_cents, currency, status) values (?, 100, 'USD', 'DISPUTED')",
				customer.getId()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}
}
