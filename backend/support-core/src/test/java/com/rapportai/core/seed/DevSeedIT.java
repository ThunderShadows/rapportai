package com.rapportai.core.seed;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rapportai.core.testsupport.PostgresContainerSupport;

/**
 * The dev seed is applied by Flyway only under the "dev" profile. Here the script is executed
 * directly, twice, inside the test's rolled-back transaction, so the shared test database stays clean.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class DevSeedIT extends PostgresContainerSupport {

	private static final String SEED = "db/seed/R__dev_seed.sql";

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	Environment env;

	@Test
	void seedIsNotOnTheDefaultFlywayPath() {
		var locations = env.getProperty("spring.flyway.locations", "classpath:db/migration");

		assertThat(locations).doesNotContain("db/seed");
	}

	@Test
	void seedLoadsTheThreeBillingCasesAndIsSafeToRunTwice() throws Exception {
		var sql = new ClassPathResource(SEED).getContentAsString(StandardCharsets.UTF_8);
		jdbc.execute(sql);
		jdbc.execute(sql); // repeatable: a second run must not duplicate anything

		// Duplicate charge: two PAID orders, same amount, same subscription.
		var duplicatePaid = jdbc.queryForObject("""
				select count(*) from customer_order o join customer c on c.id = o.customer_id
				where c.email = 'priya.shah@example.com' and o.status = 'PAID' and o.amount_cents = 4900
				""", Integer.class);
		assertThat(duplicatePaid).isEqualTo(2);

		// Failed renewal: subscription PAST_DUE and a FAILED order.
		var pastDue = jdbc.queryForObject("""
				select s.status from subscription s join customer c on c.id = s.customer_id
				where c.email = 'arjun.mehta@example.com'
				""", String.class);
		var failedOrders = jdbc.queryForObject("""
				select count(*) from customer_order o join customer c on c.id = o.customer_id
				where c.email = 'arjun.mehta@example.com' and o.status = 'FAILED'
				""", Integer.class);
		assertThat(pastDue).isEqualTo("PAST_DUE");
		assertThat(failedOrders).isEqualTo(1);

		// Proration confusion: on the team plan, with a full charge plus a smaller prorated one.
		var planCode = jdbc.queryForObject("""
				select p.code from subscription s join plan p on p.id = s.plan_id
				join customer c on c.id = s.customer_id where c.email = 'lena.fischer@example.com'
				""", String.class);
		var distinctAmounts = jdbc.queryForObject("""
				select count(distinct o.amount_cents) from customer_order o join customer c on c.id = o.customer_id
				where c.email = 'lena.fischer@example.com' and o.status = 'PAID'
				""", Integer.class);
		assertThat(planCode).isEqualTo("team-monthly");
		assertThat(distinctAmounts).isEqualTo(2);

		// Nothing duplicated by the second run.
		var seededCustomers = jdbc.queryForObject(
				"select count(*) from customer where id::text like '00000000-0000-4000-8000-%'", Integer.class);
		assertThat(seededCustomers).isEqualTo(5);
	}

	@Test
	void seedRegistersTheDemoTicketsForTheirCustomers() throws Exception {
		var sql = new ClassPathResource(SEED).getContentAsString(StandardCharsets.UTF_8);
		jdbc.execute(sql);
		jdbc.execute(sql);

		var tickets = jdbc.queryForList("""
				select t.id || ' ' || c.email from ticket t join customer c on c.id = t.customer_id
				where t.id like 'T-DEMO-%' order by t.id
				""", String.class);
		assertThat(tickets).containsExactly("T-DEMO-1 priya.shah@example.com", "T-DEMO-2 arjun.mehta@example.com",
				"T-DEMO-3 lena.fischer@example.com");
	}
}
