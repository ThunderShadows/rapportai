package com.rapportai.core.note;

import java.time.Instant;
import java.util.UUID;

import com.rapportai.core.customer.Customer;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/** A support note on a customer's account, written while handling a ticket. */
@Entity
@Table(name = "note")
public class Note {

	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	private UUID id;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "customer_id", nullable = false, updatable = false)
	private Customer customer;

	/** Ticket IDs come from the ticketing side, so they are stored as opaque text. */
	@Column(name = "ticket_id", nullable = false, updatable = false)
	private String ticketId;

	@Column(nullable = false)
	private String body;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected Note() {
		// for JPA
	}

	public Note(Customer customer, String ticketId, String body) {
		this.customer = customer;
		this.ticketId = ticketId;
		this.body = body;
		this.createdAt = Instant.now();
	}

	public UUID getId() {
		return id;
	}

	public Customer getCustomer() {
		return customer;
	}

	public String getTicketId() {
		return ticketId;
	}

	public String getBody() {
		return body;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}
}
