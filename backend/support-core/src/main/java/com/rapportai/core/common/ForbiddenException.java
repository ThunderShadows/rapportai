package com.rapportai.core.common;

/** A resource exists but belongs to another customer. Mapped to 403 problem+json. */
public class ForbiddenException extends RuntimeException {

	public ForbiddenException(String message) {
		super(message);
	}
}
