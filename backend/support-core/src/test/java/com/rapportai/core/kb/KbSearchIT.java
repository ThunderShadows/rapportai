package com.rapportai.core.kb;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.jayway.jsonpath.JsonPath;
import com.rapportai.core.testsupport.PostgresContainerSupport;

/** search_kb v1: Postgres full-text search over the policy docs loaded by V4. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class KbSearchIT extends PostgresContainerSupport {

	@Autowired
	Environment env;

	@Autowired
	JdbcClient jdbc;

	private final HttpClient http = HttpClient.newHttpClient();

	@Test
	void migrationLoadsTheThreeExamplePolicies() {
		List<String> slugs = jdbc.sql("SELECT slug FROM kb_documents ORDER BY slug").query(String.class).list();
		long marked = jdbc.sql("SELECT count(*) FROM kb_documents WHERE body LIKE 'Example policy for a demo SaaS%'")
			.query(Long.class)
			.single();

		assertThat(slugs).containsExactly("duplicate-charge-policy", "plan-change-policy", "refund-policy");
		assertThat(marked).isEqualTo(3);
	}

	@Test
	void searchColumnHasAGinIndex() {
		long gin = jdbc.sql("""
				SELECT count(*) FROM pg_indexes
				WHERE tablename = 'kb_documents' AND indexdef ILIKE '%USING gin (search)%'""")
			.query(Long.class)
			.single();

		assertThat(gin).isEqualTo(1);
	}

	// The 10 sample questions. Expected top doc chosen by hand from the policy text, before running.
	@ParameterizedTest(name = "{0} -> {1}")
	@CsvSource(delimiter = '|', textBlock = """
			I was charged twice for the same subscription            | duplicate-charge-policy
			two identical charges a few minutes apart                | duplicate-charge-policy
			Who approves a refund for a duplicate charge?            | duplicate-charge-policy
			Can I get my money back for last week's payment?         | refund-policy
			How long do I have to ask for a refund?                  | refund-policy
			Do refunds go back to my card?                           | refund-policy
			I upgraded my plan and got an extra charge               | plan-change-policy
			What happens if I downgrade to a cheaper plan?           | plan-change-policy
			Is the upgrade price prorated?                           | plan-change-policy
			Will I get a credit when I switch to a smaller plan?     | plan-change-policy
			""")
	void sampleQuestionsFindTheExpectedTopDoc(String question, String expectedSlug) throws Exception {
		var response = search("q=" + encode(question));

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(JsonPath.<String>read(response.body(), "$[0].slug")).isEqualTo(expectedSlug);
	}

	@Test
	void returnsTitleBodyAndScoresInDescendingOrder() throws Exception {
		var response = search("q=" + encode("refund a charge after a plan upgrade"));

		List<Number> raw = JsonPath.read(response.body(), "$[*].score");
		List<Double> scores = raw.stream().map(Number::doubleValue).toList();
		assertThat(scores).hasSize(3).isSortedAccordingTo((a, b) -> Double.compare(b, a));
		assertThat(scores).allSatisfy(score -> assertThat(score).isPositive());
		assertThat(JsonPath.<String>read(response.body(), "$[0].title")).isNotBlank();
		assertThat(JsonPath.<String>read(response.body(), "$[0].body")).startsWith("Example policy for a demo SaaS");
	}

	@Test
	void kLimitsTheNumberOfResults() throws Exception {
		var response = search("q=" + encode("refund a charge after a plan upgrade") + "&k=2");

		assertThat(JsonPath.<List<?>>read(response.body(), "$")).hasSize(2);
	}

	@Test
	void noMatchingTermIsAnEmptyList() throws Exception {
		var response = search("q=" + encode("how do I reset my password"));

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).isEqualTo("[]");
	}

	@ParameterizedTest
	@ValueSource(strings = { "q=refund&k=0", "q=refund&k=6", "q=refund&k=abc", "q=%20%20", "k=3" })
	void invalidQueryOrKIs422(String query) throws Exception {
		var response = search(query);

		assertThat(response.statusCode()).isEqualTo(422);
		assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
				type -> assertThat(type).startsWith("application/problem+json"));
	}

	@Test
	void missingServiceKeyIs401() throws Exception {
		var response = http.send(HttpRequest.newBuilder(uri("/api/v1/kb/search?q=refund"))
			.header("X-Customer-Id", UUID.randomUUID().toString())
			.GET()
			.build(), HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(401);
	}

	private HttpResponse<String> search(String query) throws Exception {
		// The session filter still asks for a customer on /api/** (no auth change in this PR);
		// KB search does not use it.
		return http.send(HttpRequest.newBuilder(uri("/api/v1/kb/search?" + query))
			.header("X-Service-Key", SERVICE_API_KEY)
			.header("X-Customer-Id", UUID.randomUUID().toString())
			.GET()
			.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static String encode(String text) {
		return URLEncoder.encode(text, StandardCharsets.UTF_8);
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}
}
