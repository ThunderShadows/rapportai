package com.rapportai.core.order;

import java.time.Instant;
import java.util.UUID;

import com.rapportai.core.customer.Customer;
import com.rapportai.core.subscription.Subscription;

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

/** A charge against a customer. Named customer_order because ORDER is a reserved SQL word. */
@Entity
@Table(name = "customer_order")
public class CustomerOrder {

	public enum Status {
		PAID, FAILED, REFUNDED, PARTIALLY_REFUNDED
	}

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "customer_id", nullable = false, updatable = false)
	private Customer customer;

	/** Null for one-off charges that are not tied to a subscription. */
	@ManyToOne(fetch = FetchType.LAZY)
	@JoinColumn(name = "subscription_id")
	private Subscription subscription;

	@Column(name = "amount_cents", nullable = false)
	private long amountCents;

	@Column(nullable = false)
	private String currency;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private Status status;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected CustomerOrder() {
		// for JPA
	}

	public CustomerOrder(Customer customer, Subscription subscription, long amountCents, String currency,
			Status status) {
		this.customer = customer;
		this.subscription = subscription;
		this.amountCents = amountCents;
		this.currency = currency;
		this.status = status;
		this.createdAt = Instant.now();
	}

	public UUID getId() {
		return id;
	}

	public Customer getCustomer() {
		return customer;
	}

	public Subscription getSubscription() {
		return subscription;
	}

	public long getAmountCents() {
		return amountCents;
	}

	public String getCurrency() {
		return currency;
	}

	public Status getStatus() {
		return status;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}
}
