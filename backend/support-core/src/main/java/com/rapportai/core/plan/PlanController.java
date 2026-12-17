package com.rapportai.core.plan;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.rapportai.core.common.NotFoundException;

/**
 * GET /api/v1/plans/{code}: one plan's price, currency and billing interval. agent-service reads it to
 * tell a downgrade from an upgrade before choosing a route; support-core still decides the direction
 * itself when the change is carried out. Plans are not customer data, so nothing here is scoped to the
 * session's customer.
 */
@RestController
@RequestMapping("/api/v1/plans")
public class PlanController {

	/** The API view of a plan, separate from the entity. */
	record PlanResponse(String code, String name, long priceCents, String currency, String billingInterval) {
	}

	private final PlanRepository plans;

	public PlanController(PlanRepository plans) {
		this.plans = plans;
	}

	@GetMapping("/{code}")
	PlanResponse get(@PathVariable String code) {
		return plans.findByCode(code)
			.map(plan -> new PlanResponse(plan.getCode(), plan.getName(), plan.getPriceCents(), plan.getCurrency(),
					plan.getBillingInterval().name()))
			.orElseThrow(() -> new NotFoundException("Plan not found."));
	}

}
