package com.rapportai.core.common;

/** Mapped to 404 problem+json by {@link ApiExceptionHandler}. */
public class NotFoundException extends RuntimeException {

	public NotFoundException(String message) {
		super(message);
	}
}
