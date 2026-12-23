package com.rapportai.core.approval;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.rapportai.core.common.UnprocessableException;

/**
 * The exact proposed action, validated per action. Only these records are stored and hashed, so a
 * retry that reorders keys or changes whitespace hashes the same, and anything else is a 422.
 */
public sealed interface ApprovalParams {

	/** The order, subscription or plan change the action is on; must equal the request's targetId. */
	UUID target();

	/** issue_refund: a positive integer amount in cents from one order. */
	record Refund(UUID orderId, long amountCents) implements ApprovalParams {
		@Override
		public UUID target() {
			return orderId;
		}
	}

	/** change_plan: move one subscription to the plan with this code. */
	record PlanChange(UUID subscriptionId, String planCode) implements ApprovalParams {
		@Override
		public UUID target() {
			return subscriptionId;
		}
	}

	/** cancel_plan_change: cancel one scheduled plan change before it is due. */
	record PlanChangeCancel(UUID planChangeId) implements ApprovalParams {
		@Override
		public UUID target() {
			return planChangeId;
		}
	}

	int MAX_PLAN_CODE_LENGTH = 128;

	static ApprovalParams parse(String action, Object raw) {
		if (!(raw instanceof Map<?, ?> params)) {
			throw new UnprocessableException("params must be a JSON object");
		}
		return switch (action) {
			case "issue_refund" -> {
				requireExactly(params, Set.of("orderId", "amountCents"));
				yield new Refund(uuid(params.get("orderId"), "orderId"), positiveCents(params.get("amountCents")));
			}
			case "change_plan" -> {
				requireExactly(params, Set.of("subscriptionId", "planCode"));
				yield new PlanChange(uuid(params.get("subscriptionId"), "subscriptionId"),
						planCode(params.get("planCode")));
			}
			case "cancel_plan_change" -> {
				requireExactly(params, Set.of("planChangeId"));
				yield new PlanChangeCancel(uuid(params.get("planChangeId"), "planChangeId"));
			}
			default -> throw new UnprocessableException(
					"action must be issue_refund, change_plan or cancel_plan_change");
		};
	}

	private static void requireExactly(Map<?, ?> params, Set<String> fields) {
		if (!params.keySet().equals(fields)) {
			throw new UnprocessableException("params must have exactly the fields " + fields.stream().sorted().toList());
		}
	}

	private static UUID uuid(Object value, String field) {
		if (value instanceof String text) {
			try {
				return UUID.fromString(text);
			}
			catch (IllegalArgumentException ex) {
				// falls through to the 422 below
			}
		}
		throw new UnprocessableException(field + " must be a UUID string");
	}

	/**
	 * Integers only: 4900.0, 1e2, "4900" and values beyond a long are refused, never rounded. Callers
	 * pass the raw JSON value (bound as Object), so Jackson has not coerced it.
	 */
	static long positiveCents(Object value) {
		if ((value instanceof Integer || value instanceof Long) && ((Number) value).longValue() > 0) {
			return ((Number) value).longValue();
		}
		throw new UnprocessableException("amountCents must be a positive integer");
	}

	/** A non-blank string of at most 128 characters; a number is refused, never turned into text. */
	static String planCode(Object value) {
		if (value instanceof String code && !code.isBlank() && code.length() <= MAX_PLAN_CODE_LENGTH) {
			return code;
		}
		throw new UnprocessableException("planCode must be a non-blank string");
	}
}
