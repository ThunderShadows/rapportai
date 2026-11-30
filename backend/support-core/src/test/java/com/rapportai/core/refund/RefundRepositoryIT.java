package com.rapportai.core.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.order.CustomerOrder;
import com.rapportai.core.order.CustomerOrderRepository;
import com.rapportai.core.refund.Refund.Status;
import com.rapportai.core.testsupport.PostgresContainerSupport;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class RefundRepositoryIT extends PostgresContainerSupport {

	@Autowired
	RefundRepository refunds;

	@Autowired
	CustomerOrderRepository orders;

	@Autowired
	CustomerRepository customers;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	EntityManager em;

	private CustomerOrder paidOrder(String email) {
		var customer = customers.save(new Customer(email, "Refund Customer"));
		return orders.saveAndFlush(new CustomerOrder(customer, null, 4900, "USD", CustomerOrder.Status.PAID));
	}

	@Test
	void savesRefundLinkedToOrder() {
		var order = paidOrder("refund@example.com");
		var saved = refunds.saveAndFlush(new Refund(order.getCustomer(), order, 4900, "duplicate charge", Status.PENDING));
		em.clear();

		var found = refunds.findById(saved.getId()).orElseThrow();

		assertThat(found.getOrder().getId()).isEqualTo(order.getId());
		assertThat(found.getAmountCents()).isEqualTo(4900);
		assertThat(found.getReason()).isEqualTo("duplicate charge");
		assertThat(found.getStatus()).isEqualTo(Status.PENDING);
	}

	@Test
	void databaseRejectsZeroOrNegativeRefund() {
		var order = paidOrder("zero-refund@example.com");

		assertThatThrownBy(() -> refunds.saveAndFlush(new Refund(order.getCustomer(), order, 0, "zero", Status.PENDING)))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseRejectsRefundWhoseCustomerDiffersFromTheOrders() {
		var orderOfA = paidOrder("tenant-a@example.com");
		var customerB = customers.saveAndFlush(new Customer("tenant-b@example.com", "Tenant B"));

		// Refund points at A's order but claims to belong to B: a cross-tenant link.
		assertThatThrownBy(() -> jdbc.update(
				"insert into refund (customer_id, order_id, amount_cents, reason, status) values (?, ?, 100, 'x', 'PENDING')",
				customerB.getId(), orderOfA.getId()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseRejectsRefundForMissingOrder() {
		var customer = customers.saveAndFlush(new Customer("no-order@example.com", "No Order"));

		assertThatThrownBy(() -> jdbc.update(
				"insert into refund (customer_id, order_id, amount_cents, reason, status) values (?, ?, 100, 'x', 'PENDING')",
				customer.getId(), UUID.randomUUID()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}
}
