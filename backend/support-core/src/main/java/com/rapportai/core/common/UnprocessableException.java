package com.rapportai.core.common;

/** A request that is well-formed JSON but not a valid write (422), found after bean validation. */
public class UnprocessableException extends RuntimeException {

	public UnprocessableException(String message) {
		super(message);
	}
}
