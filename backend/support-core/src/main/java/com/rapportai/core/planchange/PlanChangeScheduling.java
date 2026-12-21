package com.rapportai.core.planchange;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs ScheduledPlanChangeJob on a fixed delay, only when
 * support-core.jobs.apply-scheduled-plan-changes.enabled is "true" (a missing flag means off).
 * Scheduling itself is enabled here and nowhere else, so with the flag off nothing is scheduled.
 *
 * A fixed delay never overlaps runs on one instance; several instances are safe because the job claims
 * each row with FOR UPDATE SKIP LOCKED.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "support-core.jobs.apply-scheduled-plan-changes.enabled", havingValue = "true")
public class PlanChangeScheduling {

	@Bean
	ScheduledPlanChangeRunner scheduledPlanChangeRunner(ScheduledPlanChangeJob job) {
		return new ScheduledPlanChangeRunner(job);
	}

	/** One timed call of the job. A failed run is logged and never rethrown; the next run still happens. */
	public static class ScheduledPlanChangeRunner {

		private static final Logger log = LoggerFactory.getLogger(ScheduledPlanChangeRunner.class);

		private final ScheduledPlanChangeJob job;

		ScheduledPlanChangeRunner(ScheduledPlanChangeJob job) {
			this.job = job;
		}

		@Scheduled(fixedDelayString = "${support-core.jobs.apply-scheduled-plan-changes.delay:PT1M}",
				initialDelayString = "${support-core.jobs.apply-scheduled-plan-changes.initial-delay:PT1M}")
		void run() {
			try {
				var run = job.runOnce();
				if (!run.applied().isEmpty() || !run.skipped().isEmpty() || !run.failed().isEmpty()) {
					log.info("scheduled plan changes: {} applied, {} skipped, {} failed", run.applied().size(),
							run.skipped().size(), run.failed().size());
				}
			}
			catch (RuntimeException e) {
				log.error("scheduled plan changes: run failed: {}", e.getClass().getName()); // class only
			}
		}
	}
}
