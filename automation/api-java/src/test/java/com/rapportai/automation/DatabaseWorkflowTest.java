package com.rapportai.automation;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** The API and the system-of-record tables describe the same rows. Reads do not move ownership. */
class DatabaseWorkflowTest {

	@Test
	void customerApiMatchesTheCustomerRow() throws SQLException {
		var response = CoreClient.get("/api/v1/me/customer", Ids.PRIYA, true);
		CoreClient.assertStatus(response, 200);

		try (var connection = Database.open();
				var statement = connection.prepareStatement("SELECT email, name FROM customer WHERE id = ?")) {
			statement.setObject(1, UUID.fromString(Ids.PRIYA));
			try (var rows = statement.executeQuery()) {
				assertThat(rows.next()).isTrue();
				assertThat(rows.getString("email")).isEqualTo(response.jsonPath().getString("email"));
				assertThat(rows.getString("name")).isEqualTo(response.jsonPath().getString("name"));
			}
		}
	}

	@Test
	void orderCountMatchesTheOrderTable() throws SQLException {
		var response = CoreClient.get("/api/v1/me/orders", Ids.PRIYA, true);
		CoreClient.assertStatus(response, 200);

		try (var connection = Database.open();
				var statement = connection
					.prepareStatement("SELECT count(*) FROM customer_order WHERE customer_id = ?")) {
			statement.setObject(1, UUID.fromString(Ids.PRIYA));
			try (var rows = statement.executeQuery()) {
				assertThat(rows.next()).isTrue();
				assertThat(rows.getInt(1)).isEqualTo(response.jsonPath().getList("id").size());
			}
		}
	}

	@Test
	void crossTenantReadDoesNotChangeOrderOwnership() throws SQLException {
		var response = CoreClient.get("/api/v1/me/orders/" + Ids.ARJUN_FAILED_ORDER, Ids.PRIYA, true);
		CoreClient.assertStatus(response, 403);

		try (var connection = Database.open();
				var statement = connection
					.prepareStatement("SELECT customer_id::text FROM customer_order WHERE id = ?")) {
			statement.setObject(1, UUID.fromString(Ids.ARJUN_FAILED_ORDER));
			try (var rows = statement.executeQuery()) {
				assertThat(rows.next()).isTrue();
				assertThat(rows.getString(1)).isEqualTo(Ids.ARJUN);
			}
		}
	}

	@Test
	void devSeedLoadsFiveCustomers() throws SQLException {
		try (var connection = Database.open();
				var statement = connection.prepareStatement("SELECT count(*) FROM customer");
				var rows = statement.executeQuery()) {
			assertThat(rows.next()).isTrue();
			assertThat(rows.getInt(1)).isEqualTo(5);
		}
	}

	@Test
	void flywayVersionThreeAndDevSeedSucceeded() throws SQLException {
		try (var connection = Database.open();
				var statement = connection.prepareStatement(
						"SELECT count(*) FROM flyway_schema_history WHERE success AND (version = '3' OR script = 'R__dev_seed.sql')");
				var rows = statement.executeQuery()) {
			assertThat(rows.next()).isTrue();
			assertThat(rows.getInt(1)).isEqualTo(2);
		}
	}
}
