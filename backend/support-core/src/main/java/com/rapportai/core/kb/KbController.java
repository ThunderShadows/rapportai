package com.rapportai.core.kb;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.rapportai.core.kb.KbSearchService.InvalidSearchException;

/** GET /api/v1/kb/search?q=&k= : top-k policy documents for a free-text question. */
@RestController
@RequestMapping("/api/v1/kb")
public class KbController {

	private final KbSearchService search;

	public KbController(KbSearchService search) {
		this.search = search;
	}

	@GetMapping("/search")
	List<KbSearchHit> search(@RequestParam(required = false) String q,
			@RequestParam(defaultValue = "" + KbSearchService.DEFAULT_K) int k) {
		return search.search(q, k);
	}

	// Local to this controller, so the /me endpoints keep their current error mapping.
	@ExceptionHandler({ InvalidSearchException.class, MethodArgumentTypeMismatchException.class })
	ProblemDetail invalid(Exception ex) {
		var detail = ex instanceof InvalidSearchException ? ex.getMessage() : "k must be a whole number.";
		return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, detail);
	}
}
