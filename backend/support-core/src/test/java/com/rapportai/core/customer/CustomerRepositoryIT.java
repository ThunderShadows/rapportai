package com.rapportai.core.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;

import com.rapportai.core.testsupport.PostgresContainerSupport;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class CustomerRepositoryIT extends PostgresContainerSupport {

	@Autowired
	CustomerRepository customers;

	@Autowired
	EntityManager em;

	@Test
	void savesAndReadsBackACustomer() {
		var saved = customers.saveAndFlush(new Customer("ada@example.com", "Ada Lovelace"));
		em.clear(); // force the read to hit the database, not the persistence context

		var found = customers.findById(saved.getId()).orElseThrow();

		assertThat(found.getEmail()).isEqualTo("ada@example.com");
		assertThat(found.getName()).isEqualTo("Ada Lovelace");
		assertThat(found.getCreatedAt()).isNotNull();
	}

	@Test
	void rejectsDuplicateEmail() {
		customers.saveAndFlush(new Customer("dup@example.com", "First"));

		assertThatThrownBy(() -> customers.saveAndFlush(new Customer("dup@example.com", "Second")))
			.isInstanceOf(DataIntegrityViolationException.class);
	}
}
