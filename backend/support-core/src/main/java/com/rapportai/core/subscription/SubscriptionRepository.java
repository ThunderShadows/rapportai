package com.rapportai.core.subscription;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface SubscriptionRepository extends JpaRepository<Subscription, UUID> {

	/** Tenant-scoped list: only the given customer's subscriptions. */
	List<Subscription> findByCustomerIdOrderByCreatedAtDesc(UUID customerId);

	/** Tenant-scoped lookup: empty if the subscription is missing or belongs to someone else. */
	Optional<Subscription> findByIdAndCustomerId(UUID id, UUID customerId);
}
