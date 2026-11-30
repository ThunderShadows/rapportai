package com.rapportai.core.refund;

import java.time.Instant;
import java.util.UUID;

import com.rapportai.core.customer.Customer;
import com.rapportai.core.order.CustomerOrder;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

@Entity
@Table(name = "refund")
public class Refund {

	public enum Status {
		PENDING, SUCCEEDED, FAILED
	}

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "customer_id", nullable = false, updatable = false)
	private Customer customer;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "order_id", nullable = false, updatable = false)
	private CustomerOrder order;

	/** Always positive; the database rejects zero or negative refunds. */
	@Column(name = "amount_cents", nullable = false)
	private long amountCents;

	@Column(nullable = false)
	private String reason;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private Status status;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected Refund() {
		// for JPA
	}

	public Refund(Customer customer, CustomerOrder order, long amountCents, String reason, Status status) {
		this.customer = customer;
		this.order = order;
		this.amountCents = amountCents;
		this.reason = reason;
		this.status = status;
		this.createdAt = Instant.now();
	}

	public UUID getId() {
		return id;
	}

	public Customer getCustomer() {
		return customer;
	}

	public CustomerOrder getOrder() {
		return order;
	}

	public long getAmountCents() {
		return amountCents;
	}

	public String getReason() {
		return reason;
	}

	public Status getStatus() {
		return status;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}
}
