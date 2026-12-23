package com.rapportai.core.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import com.rapportai.core.jobs.ScheduledJobs.ScheduledJobsRunner;
import com.rapportai.core.testsupport.PostgresContainerSupport;

/**
 * application.yml turns both scheduled jobs on (plan changes and renewals); the shared integration-test
 * setup must turn both off, so no background run changes rows under another test's assertions.
 */
@SpringBootTest
class SchedulingOffInTestsIT extends PostgresContainerSupport {

	@Autowired
	ApplicationContext context;

	@Test
	void theJobsAreNotScheduledInIntegrationTests() {
		assertThat(context.getBeansOfType(ScheduledJobsRunner.class)).isEmpty();
		assertThat(context.getBeansOfType(ScheduledTaskHolder.class).values())
			.allSatisfy(holder -> assertThat(holder.getScheduledTasks()).isEmpty());
	}
}
