package com.rapportai.core.approval;

import jakarta.validation.constraints.AssertTrue;

/** Optional body of approve and reject: a note for the record. */
public record DecisionRequest(String note) {

	/** In characters (code points), like the request reason. */
	public static final int MAX_NOTE_CHARS = 1000;

	@AssertTrue(message = "note must be at most " + MAX_NOTE_CHARS + " characters")
	public boolean isNoteWithinLimit() {
		return note == null || note.codePointCount(0, note.length()) <= MAX_NOTE_CHARS;
	}
}
