package com.rapportai.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;

import com.rapportai.core.plan.Plan.BillingInterval;
import com.rapportai.core.testsupport.PostgresContainerSupport;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class PlanRepositoryIT extends PostgresContainerSupport {

	@Autowired
	PlanRepository plans;

	@Autowired
	EntityManager em;

	@Test
	void savesAndFindsPlanByCode() {
		plans.saveAndFlush(new Plan("pro-monthly", "Pro", 4900, "USD", BillingInterval.MONTH));
		em.clear();

		var found = plans.findByCode("pro-monthly").orElseThrow();

		assertThat(found.getPriceCents()).isEqualTo(4900);
		assertThat(found.getCurrency()).isEqualTo("USD");
		assertThat(found.getBillingInterval()).isEqualTo(BillingInterval.MONTH);
	}

	@Test
	void databaseRejectsNegativePrice() {
		assertThatThrownBy(() -> plans.saveAndFlush(new Plan("bad-price", "Bad", -1, "USD", BillingInterval.MONTH)))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseRejectsMalformedCurrency() {
		assertThatThrownBy(() -> plans.saveAndFlush(new Plan("bad-currency", "Bad", 100, "usd", BillingInterval.MONTH)))
			.isInstanceOf(DataIntegrityViolationException.class);
	}
}
