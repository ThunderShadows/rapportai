package com.rapportai.core.plan;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** A product plan. change_plan compares prices, so prices live here, not on each subscription. */
@Entity
@Table(name = "plan")
public class Plan {

	public enum BillingInterval {
		MONTH, YEAR
	}

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@Column(nullable = false, unique = true)
	private String code;

	@Column(nullable = false)
	private String name;

	/** Integer minor units (cents) to avoid rounding errors. */
	@Column(name = "price_cents", nullable = false)
	private long priceCents;

	/** ISO 4217 code, e.g. "USD". */
	@Column(nullable = false)
	private String currency;

	@Enumerated(EnumType.STRING)
	@Column(name = "billing_interval", nullable = false)
	private BillingInterval billingInterval;

	protected Plan() {
		// for JPA
	}

	public Plan(String code, String name, long priceCents, String currency, BillingInterval billingInterval) {
		this.code = code;
		this.name = name;
		this.priceCents = priceCents;
		this.currency = currency;
		this.billingInterval = billingInterval;
	}

	public UUID getId() {
		return id;
	}

	public String getCode() {
		return code;
	}

	public String getName() {
		return name;
	}

	public long getPriceCents() {
		return priceCents;
	}

	public String getCurrency() {
		return currency;
	}

	public BillingInterval getBillingInterval() {
		return billingInterval;
	}
}
