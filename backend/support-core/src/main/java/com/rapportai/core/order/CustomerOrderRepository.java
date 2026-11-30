package com.rapportai.core.order;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface CustomerOrderRepository extends JpaRepository<CustomerOrder, UUID> {

	/** Tenant-scoped list: only the given customer's orders. */
	List<CustomerOrder> findByCustomerIdOrderByCreatedAtDesc(UUID customerId);

	/** Tenant-scoped lookup: empty if the order is missing or belongs to someone else. */
	Optional<CustomerOrder> findByIdAndCustomerId(UUID id, UUID customerId);
}
