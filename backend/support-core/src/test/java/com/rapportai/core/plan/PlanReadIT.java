package com.rapportai.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

import com.jayway.jsonpath.JsonPath;
import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.testsupport.PostgresContainerSupport;

/**
 * GET /api/v1/plans/{code}: one plan's price, currency and interval, so the agent can tell a downgrade
 * from an upgrade before choosing a route. Plans are not customer data; the session filter still
 * requires the service key (and a customer id, as on every /api/** path).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlanReadIT extends PostgresContainerSupport {

	@Autowired
	Environment env;

	@Autowired
	PlanRepository plans;

	private final HttpClient http = HttpClient.newHttpClient();

	private String code;

	@BeforeEach
	void seed() {
		code = "basic-" + UUID.randomUUID();
		plans.save(new Plan(code, "Basic", 900, "USD", BillingInterval.MONTH));
	}

	@Test
	void knownPlanReturnsItsPriceCurrencyAndInterval() throws Exception {
		var response = get("/api/v1/plans/" + code, true);

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo(code);
		assertThat(JsonPath.<String>read(response.body(), "$.name")).isEqualTo("Basic");
		assertThat(JsonPath.<Integer>read(response.body(), "$.priceCents")).isEqualTo(900);
		assertThat(JsonPath.<String>read(response.body(), "$.currency")).isEqualTo("USD");
		assertThat(JsonPath.<String>read(response.body(), "$.billingInterval")).isEqualTo("MONTH");
		assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$")).hasSize(5);
	}

	@Test
	void unknownPlanIs404ProblemJson() throws Exception {
		var response = get("/api/v1/plans/no-such-plan-" + UUID.randomUUID(), true);

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(response.headers().firstValue("Content-Type"))
			.hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
	}

	@Test
	void withoutTheServiceKeyIs401() throws Exception {
		var response = get("/api/v1/plans/" + code, false);

		assertThat(response.statusCode()).isEqualTo(401);
	}

	@ParameterizedTest
	@ValueSource(strings = { "/api/v1/%70lans/CODE", "/api/v1/plans;x=1/CODE", "/api/v1/plans/CODE;x=1",
			"//api/v1/plans/CODE", "/api//v1/plans/CODE", "/api/v1/me/../plans/CODE",
			"/api/v1/me/%2e%2e/plans/CODE" })
	void anOddPathIs400(String path) throws Exception {
		var response = get(path.replace("CODE", code), true);

		assertThat(response.statusCode()).as(path).isEqualTo(400);
	}

	private HttpResponse<String> get(String path, boolean withKey) throws Exception {
		var request = HttpRequest.newBuilder(uri(path)).header("X-Customer-Id", UUID.randomUUID().toString());
		if (withKey) {
			request.header("X-Service-Key", SERVICE_API_KEY);
		}
		return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
	}

	private URI uri(String path) {
		return URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path);
	}

}
