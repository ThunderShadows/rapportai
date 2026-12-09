package com.rapportai.core.note;

import com.rapportai.core.idempotency.IdempotencyKey;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Body of POST /api/v1/me/notes. Text is validated but never trimmed or rewritten. */
public record AddNoteRequest(@NotBlank @Size(max = IdempotencyKey.MAX_ID_LENGTH) String ticketId,
		@NotBlank @Size(max = AddNoteRequest.MAX_BODY_LENGTH) String body) {

	public static final int MAX_BODY_LENGTH = 4000;
}
