package com.rapportai.automation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Contract and negative cases for the session read API. The dev seed is the fixture. */
class SupportCoreContractTest {

	@Test
	void healthIsUpWithoutAServiceKey() {
		var response = CoreClient.get("/actuator/health", null, false);

		CoreClient.assertStatus(response, 200);
		assertThat(response.jsonPath().getString("status")).isEqualTo("UP");
	}

	@Test
	void sessionCustomerMatchesTheSeed() {
		var response = CoreClient.get("/api/v1/me/customer", Ids.PRIYA, true);

		CoreClient.assertStatus(response, 200);
		assertThat(response.contentType()).startsWith("application/json");
		assertThat(response.jsonPath().getString("id")).isEqualTo(Ids.PRIYA);
		assertThat(response.jsonPath().getString("email")).isEqualTo("priya.shah@example.com");
		assertThat(response.jsonPath().getString("name")).isEqualTo("Priya Shah");
		assertThat(response.jsonPath().getString("createdAt")).isNotBlank();
	}

	@Test
	void subscriptionsListTheSessionPlan() {
		var response = CoreClient.get("/api/v1/me/subscriptions", Ids.PRIYA, true);

		CoreClient.assertStatus(response, 200);
		assertThat(response.jsonPath().getList("planCode", String.class)).containsExactly("pro-monthly");
		assertThat(response.jsonPath().getString("[0].status")).isEqualTo("ACTIVE");
		assertThat(response.jsonPath().getLong("[0].priceCents")).isEqualTo(4900L);
	}

	@Test
	void ordersListNewestFirst() {
		var response = CoreClient.get("/api/v1/me/orders", Ids.PRIYA, true);

		CoreClient.assertStatus(response, 200);
		assertThat(response.jsonPath().getList("id", String.class)).containsExactly(Ids.PRIYA_NEWER_ORDER,
				Ids.PRIYA_OLDER_ORDER);
		assertThat(response.jsonPath().getList("amountCents", Integer.class)).containsExactly(4900, 4900);
		assertThat(response.jsonPath().getList("status", String.class)).containsExactly("PAID", "PAID");
	}

	@Test
	void missingServiceKeyIsProblem401() {
		var response = CoreClient.get("/api/v1/me/customer", Ids.PRIYA, false);

		CoreClient.assertStatus(response, 401);
		assertProblem(response, "service key");
	}

	@Test
	void wrongServiceKeyIs401() {
		var response = io.restassured.RestAssured.given()
			.baseUri(StackConfig.coreUrl())
			.header("X-Service-Key", "not-the-key")
			.header("X-Customer-Id", Ids.PRIYA)
			.when()
			.get("/api/v1/me/customer");

		CoreClient.assertStatus(response, 401);
		assertProblem(response, "service key");
	}

	@Test
	void malformedCustomerHeaderIs401() {
		var response = io.restassured.RestAssured.given()
			.baseUri(StackConfig.coreUrl())
			.header("X-Service-Key", StackConfig.serviceKey())
			.header("X-Customer-Id", "not-a-uuid")
			.when()
			.get("/api/v1/me/customer");

		CoreClient.assertStatus(response, 401);
		assertProblem(response, "X-Customer-Id");
	}

	@Test
	void unknownCustomerIs404() {
		var response = CoreClient.get("/api/v1/me/customer", Ids.UNKNOWN, true);

		CoreClient.assertStatus(response, 404);
		assertThat(response.contentType()).startsWith("application/problem+json");
		assertThat(response.jsonPath().getString("detail")).isEqualTo("Customer not found.");
	}

	@Test
	void crossTenantOrderIs403AndDoesNotLeakTheOwner() {
		var response = CoreClient.get("/api/v1/me/orders/" + Ids.ARJUN_FAILED_ORDER, Ids.PRIYA, true);

		CoreClient.assertStatus(response, 403);
		assertThat(response.contentType()).startsWith("application/problem+json");
		assertThat(response.jsonPath().getString("detail")).isEqualTo("Order belongs to another customer.");
		assertThat(response.asString()).doesNotContain(Ids.ARJUN);
	}

	@Test
	void unknownOrderIs404() {
		var response = CoreClient.get("/api/v1/me/orders/" + Ids.UNKNOWN, Ids.PRIYA, true);

		CoreClient.assertStatus(response, 404);
		assertThat(response.jsonPath().getString("detail")).isEqualTo("Order not found.");
	}

	@Test
	void malformedOrderIdIs400() {
		var response = CoreClient.get("/api/v1/me/orders/not-a-uuid", Ids.PRIYA, true);

		CoreClient.assertStatus(response, 400);
		assertThat(response.contentType()).startsWith("application/problem+json");
	}

	private static void assertProblem(io.restassured.response.Response response, String detailPart) {
		assertThat(response.contentType()).startsWith("application/problem+json");
		assertThat(response.jsonPath().getInt("status")).isEqualTo(response.statusCode());
		assertThat(response.jsonPath().getString("detail")).contains(detailPart);
	}
}
