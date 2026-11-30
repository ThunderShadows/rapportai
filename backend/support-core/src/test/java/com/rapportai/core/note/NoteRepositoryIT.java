package com.rapportai.core.note;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rapportai.core.customer.Customer;
import com.rapportai.core.customer.CustomerRepository;
import com.rapportai.core.testsupport.PostgresContainerSupport;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class NoteRepositoryIT extends PostgresContainerSupport {

	@Autowired
	NoteRepository notes;

	@Autowired
	CustomerRepository customers;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	EntityManager em;

	@Test
	void savesNoteForTicket() {
		var customer = customers.save(new Customer("note@example.com", "Note Owner"));
		var saved = notes.saveAndFlush(new Note(customer, "T-1001", "Customer reports a double charge."));
		em.clear();

		var found = notes.findById(saved.getId()).orElseThrow();

		assertThat(found.getCustomer().getId()).isEqualTo(customer.getId());
		assertThat(found.getTicketId()).isEqualTo("T-1001");
		assertThat(found.getBody()).isEqualTo("Customer reports a double charge.");
	}

	@Test
	void databaseRejectsBlankBody() {
		var customer = customers.save(new Customer("blank-note@example.com", "Blank"));

		assertThatThrownBy(() -> notes.saveAndFlush(new Note(customer, "T-1002", "   ")))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void databaseRejectsNoteForMissingCustomer() {
		assertThatThrownBy(() -> jdbc.update(
				"insert into note (customer_id, ticket_id, body) values (?, 'T-1003', 'orphan')", UUID.randomUUID()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}
}
