package com.rapportai.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rapportai.core.testsupport.PostgresContainerSupport;

/**
 * Boots the whole application against the shared test database (same image, same init script
 * as docker-compose), connecting as the support_core role (not the superuser).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SupportCoreApplicationIT extends PostgresContainerSupport {

	// Uses the application's own DataSource (connection pool), not a separate connection.
	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	Environment env;

	@Test
	void healthEndpointIsUp() throws Exception {
		var port = env.getRequiredProperty("local.server.port");
		var response = HttpClient.newHttpClient().send(
				HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health")).build(),
				HttpResponse.BodyHandlers.ofString());

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("\"status\":\"UP\"");
	}

	@Test
	void flywayBaselineMigrationApplied() {
		Boolean success = jdbc.queryForObject(
				"select success from flyway_schema_history where version = '1'", Boolean.class);

		assertThat(success).isTrue();
	}

	@Test
	void vectorExtensionPresentInSupportCoreDatabase() {
		Integer count = jdbc.queryForObject(
				"select count(*) from pg_extension where extname = 'vector'", Integer.class);

		assertThat(count).isEqualTo(1);
	}

	@Test
	void applicationConnectsAsSupportCoreRoleNotSuperuser() {
		String user = jdbc.queryForObject("select current_user", String.class);
		Boolean superuser = jdbc.queryForObject(
				"select rolsuper from pg_roles where rolname = current_user", Boolean.class);

		assertThat(user).isEqualTo("support_core");
		assertThat(superuser).isFalse();
	}
}
