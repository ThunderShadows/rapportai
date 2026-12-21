package com.rapportai.core.planchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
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
import com.rapportai.core.planchange.PlanChangeScheduling.ScheduledPlanChangeRunner;
import com.rapportai.core.planchange.ScheduledPlanChangeJob.Run;

/**
 * The timer around ScheduledPlanChangeJob: registered only when the flag is "true", off when the flag
 * is missing, and a failing run never escapes. Small contexts, no database; the job is a mock.
 */
class PlanChangeSchedulingTest {

	private static final String ENABLED = "support-core.jobs.apply-scheduled-plan-changes.enabled";

	private final ScheduledPlanChangeJob job = mock(ScheduledPlanChangeJob.class);

	private final ApplicationContextRunner contexts = new ApplicationContextRunner()
		.withBean(ScheduledPlanChangeJob.class, () -> job)
		.withUserConfiguration(PlanChangeScheduling.class)
		// Registered, but never fires while a test runs.
		.withPropertyValues("support-core.jobs.apply-scheduled-plan-changes.initial-delay=PT1H");

	@Test
	void flagFalseRegistersNothing() {
		contexts.withPropertyValues(ENABLED + "=false").run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(ScheduledPlanChangeRunner.class);
			assertThat(scheduledTasks(context)).isEmpty();
		});
	}

	@Test
	void flagMissingIsTheSameAsFalse() {
		contexts.run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(ScheduledPlanChangeRunner.class);
			assertThat(scheduledTasks(context)).isEmpty();
		});
	}

	@Test
	void flagTrueRegistersOneFixedDelayTaskOfOneMinute() {
		contexts.withPropertyValues(ENABLED + "=true").run(context -> {
			assertThat(context).hasSingleBean(ScheduledPlanChangeRunner.class);
			var tasks = scheduledTasks(context);
			assertThat(tasks).hasSize(1);
			var task = tasks.get(0).getTask();
			assertThat(task).isInstanceOf(FixedDelayTask.class);
			assertThat(((FixedDelayTask) task).getIntervalDuration()).isEqualTo(Duration.ofMinutes(1));
			assertThat(((FixedDelayTask) task).getInitialDelayDuration()).isEqualTo(Duration.ofHours(1));
			assertThat(task.getRunnable().toString()).contains("ScheduledPlanChangeRunner.run");
		});
		verify(job, never()).runOnce(); // it did not fire during the test
	}

	@Test
	void aRunThatThrowsNeverEscapes() {
		when(job.runOnce()).thenThrow(new IllegalStateException("database unavailable"));

		assertThatCode(() -> new ScheduledPlanChangeRunner(job).run()).doesNotThrowAnyException();
		verify(job, times(1)).runOnce();
	}

	@Test
	void eachRunCallsTheJobOnce() {
		when(job.runOnce()).thenReturn(new Run(List.of(), List.of(), List.of()));
		var runner = new ScheduledPlanChangeRunner(job);

		runner.run();
		runner.run();

		verify(job, times(2)).runOnce();
	}

	private static List<ScheduledTask> scheduledTasks(AssertableApplicationContext context) {
		return context.getBeansOfType(ScheduledTaskHolder.class)
			.values()
			.stream()
			.flatMap(holder -> holder.getScheduledTasks().stream())
			.toList();
	}
}
