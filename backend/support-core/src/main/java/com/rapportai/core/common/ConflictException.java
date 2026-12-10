package com.rapportai.core.common;

/** The write clashes with the current state (409), for example an approval that is already open. */
public class ConflictException extends RuntimeException {

	public ConflictException(String message) {
		super(message);
	}
}
