package com.rapportai.core.kb;

import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * search_kb v1: Postgres full-text search. A document matches if it contains ANY of the query's
 * words (after English stemming and stop-word removal); ts_rank orders the matches.
 */
@Service
public class KbSearchService {

	public static final int DEFAULT_K = 3;

	public static final int MAX_K = 5;

	// plainto_tsquery parses free text safely and joins its lexemes with '&' (all must match).
	// Swapping '&' for '|' makes it match any of them, so a long question still finds documents.
	// The lexemes are already stemmed, so they are re-parsed with the 'simple' config (no re-stemming).
	private static final String SEARCH_SQL = """
			SELECT slug, title, body, ts_rank(search, query) AS score
			FROM kb_documents,
			     to_tsquery('simple', replace(plainto_tsquery('english', :q)::text, ' & ', ' | ')) AS query
			WHERE search @@ query
			ORDER BY score DESC, slug
			LIMIT :k""";

	private final JdbcClient jdbc;

	public KbSearchService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(readOnly = true)
	public List<KbSearchHit> search(String q, int k) {
		if (q == null || q.isBlank()) {
			throw new InvalidSearchException("q must not be blank.");
		}
		if (k < 1 || k > MAX_K) {
			throw new InvalidSearchException("k must be between 1 and " + MAX_K + ".");
		}
		return jdbc.sql(SEARCH_SQL).param("q", q).param("k", k).query(KbSearchHit.class).list();
	}

	/** Bad search input; returned as 422. */
	public static class InvalidSearchException extends RuntimeException {

		public InvalidSearchException(String message) {
			super(message);
		}
	}
}
