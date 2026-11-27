package com.rapportai.core.subscription;

import java.time.Instant;
import java.util.UUID;

import com.rapportai.core.customer.Customer;
import com.rapportai.core.plan.Plan;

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
@Table(name = "subscription")
public class Subscription {

	public enum Status {
		TRIALING, ACTIVE, PAST_DUE, CANCELED
	}

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "customer_id", nullable = false, updatable = false)
	private Customer customer;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "plan_id", nullable = false)
	private Plan plan;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private Status status;

	@Column(name = "current_period_end", nullable = false)
	private Instant currentPeriodEnd;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected Subscription() {
		// for JPA
	}

	public Subscription(Customer customer, Plan plan, Status status, Instant currentPeriodEnd) {
		this.customer = customer;
		this.plan = plan;
		this.status = status;
		this.currentPeriodEnd = currentPeriodEnd;
		this.createdAt = Instant.now();
	}

	public UUID getId() {
		return id;
	}

	public Customer getCustomer() {
		return customer;
	}

	public Plan getPlan() {
		return plan;
	}

	public Status getStatus() {
		return status;
	}

	public Instant getCurrentPeriodEnd() {
		return currentPeriodEnd;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}
}
