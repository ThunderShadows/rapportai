package com.rapportai.core.me;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.rapportai.core.common.ForbiddenException;
import com.rapportai.core.common.NotFoundException;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.order.CustomerOrderRepository;
import com.rapportai.core.subscription.Subscription;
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

	private final JdbcClient jdbc;

	public MeQueryService(CustomerRepository customers, SubscriptionRepository subscriptions,
			CustomerOrderRepository orders, JdbcClient jdbc) {
		this.customers = customers;
		this.subscriptions = subscriptions;
		this.orders = orders;
		this.jdbc = jdbc;
	}

	public CustomerResponse customer(UUID customerId) {
		return customers.findById(customerId)
			.map(CustomerResponse::from)
			.orElseThrow(() -> new NotFoundException("Customer not found."));
	}

	public List<SubscriptionResponse> subscriptions(UUID customerId) {
		var owned = subscriptions.findByCustomerIdOrderByCreatedAtDesc(customerId);
		var pending = pendingPlanChanges(customerId, owned.stream().map(Subscription::getId).toList());
		return owned.stream().map(s -> SubscriptionResponse.from(s, pending.get(s.getId()))).toList();
	}

	public SubscriptionResponse subscription(UUID customerId, UUID subscriptionId) {
		// Ownership first (403/404): nothing about another customer's subscription is read.
		var subscription = subscriptions.findByIdAndCustomerId(subscriptionId, customerId)
			.orElseThrow(() -> subscriptions.existsById(subscriptionId)
					? new ForbiddenException("Subscription belongs to another customer.")
					: new NotFoundException("Subscription not found."));
		var pending = pendingPlanChanges(customerId, List.of(subscriptionId));
		return SubscriptionResponse.from(subscription, pending.get(subscriptionId));
	}

	/**
	 * The SCHEDULED change of each subscription (at most one each: plan_change_one_scheduled_idx), in one
	 * query. Filtered by the session customer as well as the ids, so another customer's row never comes
	 * back. APPLIED and SKIPPED changes are history, not pending.
	 */
	private Map<UUID, PendingPlanChangeResponse> pendingPlanChanges(UUID customerId, Collection<UUID> ids) {
		var pending = new HashMap<UUID, PendingPlanChangeResponse>();
		if (ids.isEmpty()) {
			return pending;
		}
		jdbc.sql("""
				SELECT pc.subscription_id, pc.id, p.code, p.name, pc.direction, pc.effective_at
				FROM plan_change pc JOIN plan p ON p.id = pc.to_plan_id
				WHERE pc.customer_id = :customer AND pc.subscription_id IN (:ids) AND pc.status = 'SCHEDULED'""")
			.param("customer", customerId)
			.param("ids", ids)
			.query((rs, row) -> {
				pending.put(rs.getObject(1, UUID.class),
						new PendingPlanChangeResponse(rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
								rs.getString(5), rs.getObject(6, OffsetDateTime.class).toInstant()));
				return null;
			})
			.list();
		return pending;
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
