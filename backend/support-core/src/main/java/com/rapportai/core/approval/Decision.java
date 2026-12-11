package com.rapportai.core.approval;

/** What a person decides on a PENDING approval, and the status it sets. */
public enum Decision {

	APPROVE("APPROVED"), REJECT("REJECTED");

	private final String status;

	Decision(String status) {
		this.status = status;
	}

	public String status() {
		return status;
	}
}
