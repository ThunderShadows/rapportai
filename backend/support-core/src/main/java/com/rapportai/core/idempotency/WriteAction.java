package com.rapportai.core.idempotency;

/** The write actions from the action catalog; the wire name is what idempotency_keys stores. */
public enum WriteAction {

	ADD_NOTE("add_note"), ISSUE_REFUND("issue_refund"), CHANGE_PLAN("change_plan"),
	CANCEL_SUBSCRIPTION("cancel_subscription"), ESCALATE_TO_HUMAN("escalate_to_human"),
	REQUEST_APPROVAL("request_approval"), CANCEL_PLAN_CHANGE("cancel_plan_change");

	private final String wireName;

	WriteAction(String wireName) {
		this.wireName = wireName;
	}

	public String wireName() {
		return wireName;
	}
}
