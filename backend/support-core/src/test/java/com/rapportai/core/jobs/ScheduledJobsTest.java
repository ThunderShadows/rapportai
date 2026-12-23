package com.rapportai.core.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import com.rapportai.core.billing.SubscriptionRenewalJob;
import com.rapportai.core.jobs.ScheduledJobs.ScheduledJobsRunner;
import com.rapportai.core.planchange.ScheduledPlanChangeJob;

/**
 * The timer around the two jobs: registered only when a flag is "true", each job run only when its own
 * flag is "true", plan changes before renewals, and a failing job never stops the other or escapes.
 * Small contexts, no database; both jobs are mocks.
 */
class ScheduledJobsTest {

	private static final String PLAN_CHANGES = "support-core.jobs.apply-scheduled-plan-changes.enabled";

	private static final String RENEWALS = "support-core.jobs.renew-subscriptions.enabled";

	private final ScheduledPlanChangeJob planChangeJob = mock(ScheduledPlanChangeJob.class);

	private final SubscriptionRenewalJob renewalJob = mock(SubscriptionRenewalJob.class);

	private final ApplicationContextRunner contexts = new ApplicationContextRunner()
		.withBean(ScheduledPlanChangeJob.class, () -> planChangeJob)
		.withBean(SubscriptionRenewalJob.class, () -> renewalJob)
		.withUserConfiguration(ScheduledJobs.class)
		// Registered, but never fires while a test runs.
		.withPropertyValues("support-core.jobs.apply-scheduled-plan-changes.initial-delay=PT1H");

	ScheduledJobsTest() {
		when(planChangeJob.runOnce()).thenReturn(new ScheduledPlanChangeJob.Run(List.of(), List.of(), List.of()));
		when(renewalJob.runOnce()).thenReturn(new SubscriptionRenewalJob.Run(List.of(), List.of(), List.of()));
	}

	// --- 1-5: the plan-change flag, as before the renewal job was added ---

	@Test
	void flagFalseRegistersNothing() {
		contexts.withPropertyValues(PLAN_CHANGES + "=false").run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(ScheduledJobsRunner.class);
			assertThat(scheduledTasks(context)).isEmpty();
		});
	}

	@Test
	void flagMissingIsTheSameAsFalse() {
		contexts.run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(ScheduledJobsRunner.class);
			assertThat(scheduledTasks(context)).isEmpty();
		});
	}

	@Test
	void flagTrueRegistersOneFixedDelayTaskOfOneMinute() {
		contexts.withPropertyValues(PLAN_CHANGES + "=true").run(context -> {
			assertThat(context).hasSingleBean(ScheduledJobsRunner.class);
			var tasks = scheduledTasks(context);
			assertThat(tasks).hasSize(1);
			var task = tasks.get(0).getTask();
			assertThat(task).isInstanceOf(FixedDelayTask.class);
			assertThat(((FixedDelayTask) task).getIntervalDuration()).isEqualTo(Duration.ofMinutes(1));
			assertThat(((FixedDelayTask) task).getInitialDelayDuration()).isEqualTo(Duration.ofHours(1));
			assertThat(task.getRunnable().toString()).contains("ScheduledJobsRunner.run");
		});
		verify(planChangeJob, never()).runOnce(); // it did not fire during the test
	}

	@Test
	void aRunThatThrowsNeverEscapes() {
		when(planChangeJob.runOnce()).thenThrow(new IllegalStateException("database unavailable"));

		assertThatCode(() -> new ScheduledJobsRunner(planChangeJob, renewalJob, true, false).run())
			.doesNotThrowAnyException();
		verify(planChangeJob, times(1)).runOnce();
	}

	@Test
	void eachRunCallsTheJobOnce() {
		var runner = new ScheduledJobsRunner(planChangeJob, renewalJob, true, false);

		runner.run();
		runner.run();

		verify(planChangeJob, times(2)).runOnce();
	}

	// --- 6-11: the renewal flag ---

	@Test
	void theRenewalFlagAloneRegistersTheTimerAndRunsOnlyRenewals() {
		contexts.withPropertyValues(RENEWALS + "=true").run(context -> {
			assertThat(context).hasSingleBean(ScheduledJobsRunner.class);
			assertThat(scheduledTasks(context)).hasSize(1);

			context.getBean(ScheduledJobsRunner.class).run();

			verify(renewalJob, times(1)).runOnce();
			verify(planChangeJob, never()).runOnce();
		});
	}

	@Test
	void withBothFlagsPlanChangesRunBeforeRenewals() {
		contexts.withPropertyValues(PLAN_CHANGES + "=true", RENEWALS + "=true").run(context -> {
			assertThat(scheduledTasks(context)).hasSize(1); // one timer for both

			context.getBean(ScheduledJobsRunner.class).run();

			var order = inOrder(planChangeJob, renewalJob);
			order.verify(planChangeJob).runOnce();
			order.verify(renewalJob).runOnce();
		});
	}

	@Test
	void aFailingPlanChangeRunStillRunsRenewals() {
		when(planChangeJob.runOnce()).thenThrow(new IllegalStateException("database unavailable"));

		assertThatCode(() -> new ScheduledJobsRunner(planChangeJob, renewalJob, true, true).run())
			.doesNotThrowAnyException();
		verify(renewalJob, times(1)).runOnce();
	}

	@Test
	void aFailingRenewalRunNeverEscapesAndTheNextRunCallsBothAgain() {
		when(renewalJob.runOnce()).thenThrow(new IllegalStateException("database unavailable"));
		var runner = new ScheduledJobsRunner(planChangeJob, renewalJob, true, true);

		assertThatCode(runner::run).doesNotThrowAnyException();
		assertThatCode(runner::run).doesNotThrowAnyException();

		verify(planChangeJob, times(2)).runOnce();
		verify(renewalJob, times(2)).runOnce();
	}

	@Test
	void aMissingRenewalFlagMeansRenewalsAreOff() {
		contexts.withPropertyValues(PLAN_CHANGES + "=true").run(context -> {
			context.getBean(ScheduledJobsRunner.class).run();

			verify(planChangeJob, times(1)).runOnce();
			verify(renewalJob, never()).runOnce();
		});
	}

	@Test
	void aRenewalFlagThatIsNotExactlyTrueIsOff() {
		contexts.withPropertyValues(RENEWALS + "=yes").run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(ScheduledJobsRunner.class);
		});
		contexts.withPropertyValues(PLAN_CHANGES + "=true", RENEWALS + "=yes").run(context -> {
			assertThat(context).hasNotFailed();
			context.getBean(ScheduledJobsRunner.class).run();

			verify(renewalJob, never()).runOnce();
		});
	}

	private static List<ScheduledTask> scheduledTasks(AssertableApplicationContext context) {
		return context.getBeansOfType(ScheduledTaskHolder.class)
			.values()
			.stream()
			.flatMap(holder -> holder.getScheduledTasks().stream())
			.toList();
	}
}
