package com.rapportai.automation.cucumber;

import com.rapportai.automation.CoreClient;
import com.rapportai.automation.Database;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.UUID;

import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import io.restassured.response.Response;

/** Readable scenarios over the same client and database the JUnit tests use. */
public class AccountSteps {

	private Response response;

	@When("the client reads {string} as {string}")
	public void theClientReadsAs(String path, String customerId) {
		response = CoreClient.get(path, customerId, true);
	}

	@When("the client reads {string} as {string} without a service key")
	public void theClientReadsWithoutAServiceKey(String path, String customerId) {
		response = CoreClient.get(path, customerId, false);
	}

	@Then("the status is {int}")
	public void theStatusIs(int status) {
		CoreClient.assertStatus(response, status);
	}

	@Then("the json field {string} is {string}")
	public void theJsonFieldIs(String field, String value) {
		assertThat(response.jsonPath().getString(field)).isEqualTo(value);
	}

	@Then("the response is a problem document")
	public void theResponseIsAProblemDocument() {
		assertThat(response.contentType()).startsWith("application/problem+json");
		assertThat(response.jsonPath().getInt("status")).isEqualTo(response.statusCode());
	}

	@Then("the customer row {string} has email {string}")
	public void theCustomerRowHasEmail(String id, String email) throws SQLException {
		try (var connection = Database.open();
				var statement = connection.prepareStatement("SELECT email FROM customer WHERE id = ?")) {
			statement.setObject(1, UUID.fromString(id));
			try (var rows = statement.executeQuery()) {
				assertThat(rows.next()).isTrue();
				assertThat(rows.getString(1)).isEqualTo(email);
			}
		}
	}

	@Then("order {string} belongs to {string}")
	public void orderBelongsTo(String orderId, String customerId) throws SQLException {
		try (var connection = Database.open();
				var statement = connection
					.prepareStatement("SELECT customer_id::text FROM customer_order WHERE id = ?")) {
			statement.setObject(1, UUID.fromString(orderId));
			try (var rows = statement.executeQuery()) {
				assertThat(rows.next()).isTrue();
				assertThat(rows.getString(1)).isEqualTo(customerId);
			}
		}
	}
}
