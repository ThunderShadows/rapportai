package com.rapportai.core.me;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.rapportai.core.common.ForbiddenException;
import com.rapportai.core.common.NotFoundException;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.order.CustomerOrderRepository;
import com.rapportai.core.subscription.SubscriptionRepository;

/**
 * The read actions. Every query takes the session customer's ID and filters by it; nothing here
 * accepts a customer ID from the request body or path.
 */
@Service
@Transactional(readOnly = true)
public class MeQueryService {

	private final CustomerRepository customers;

	private final SubscriptionRepository subscriptions;

	private final CustomerOrderRepository orders;

	public MeQueryService(CustomerRepository customers, SubscriptionRepository subscriptions,
			CustomerOrderRepository orders) {
		this.customers = customers;
		this.subscriptions = subscriptions;
		this.orders = orders;
	}

	public CustomerResponse customer(UUID customerId) {
		return customers.findById(customerId)
			.map(CustomerResponse::from)
			.orElseThrow(() -> new NotFoundException("Customer not found."));
	}

	public List<SubscriptionResponse> subscriptions(UUID customerId) {
		return subscriptions.findByCustomerIdOrderByCreatedAtDesc(customerId)
			.stream()
			.map(SubscriptionResponse::from)
			.toList();
	}

	public SubscriptionResponse subscription(UUID customerId, UUID subscriptionId) {
		return subscriptions.findByIdAndCustomerId(subscriptionId, customerId)
			.map(SubscriptionResponse::from)
			.orElseThrow(() -> subscriptions.existsById(subscriptionId)
					? new ForbiddenException("Subscription belongs to another customer.")
					: new NotFoundException("Subscription not found."));
	}

	public List<OrderResponse> orders(UUID customerId) {
		return orders.findByCustomerIdOrderByCreatedAtDesc(customerId).stream().map(OrderResponse::from).toList();
	}

	public OrderResponse order(UUID customerId, UUID orderId) {
		return orders.findByIdAndCustomerId(orderId, customerId)
			.map(OrderResponse::from)
			.orElseThrow(() -> orders.existsById(orderId) ? new ForbiddenException("Order belongs to another customer.")
					: new NotFoundException("Order not found."));
	}
}
