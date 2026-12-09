package com.rapportai.core.note;

import static com.rapportai.core.common.SessionCustomerFilter.CUSTOMER_ID_ATTRIBUTE;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

/** POST /api/v1/me/notes (add_note). The customer comes from the session, never the body. */
@RestController
@RequestMapping("/api/v1/me")
public class NoteController {

	public static final String REPLAYED_HEADER = "Idempotent-Replayed";

	private final NoteWriteService notes;

	public NoteController(NoteWriteService notes) {
		this.notes = notes;
	}

	@PostMapping("/notes")
	ResponseEntity<String> addNote(@RequestAttribute(CUSTOMER_ID_ATTRIBUTE) UUID customerId,
			@Valid @RequestBody AddNoteRequest request) {
		var result = notes.addNote(customerId, request);
		var response = ResponseEntity.status(result.status()).contentType(MediaType.APPLICATION_JSON);
		if (result.replayed()) {
			response.header(REPLAYED_HEADER, "true");
		}
		return response.body(result.body()); // the stored JSON, byte for byte
	}
}
