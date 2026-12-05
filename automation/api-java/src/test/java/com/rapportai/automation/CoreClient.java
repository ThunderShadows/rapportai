package com.rapportai.automation;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

public final class CoreClient {

	private CoreClient() {
	}

	public static Response get(String path, String customerId, boolean withKey) {
		RequestSpecification request = given().baseUri(StackConfig.coreUrl());
		if (withKey) {
			request = request.header("X-Service-Key", StackConfig.serviceKey());
		}
		if (customerId != null) {
			request = request.header("X-Customer-Id", customerId);
		}
		return request.when().get(path);
	}

	public static void assertStatus(Response response, int status) {
		assertThat(response.statusCode())
			.withFailMessage("expected %s but was %s: %s", status, response.statusCode(), response.asString())
			.isEqualTo(status);
	}
}
