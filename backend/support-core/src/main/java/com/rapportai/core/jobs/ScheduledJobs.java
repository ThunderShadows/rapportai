package com.rapportai.core.jobs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import com.rapportai.core.billing.SubscriptionRenewalJob;
import com.rapportai.core.planchange.ScheduledPlanChangeJob;

/**
 * Runs the background jobs on one fixed delay: ScheduledPlanChangeJob when
 * support-core.jobs.apply-scheduled-plan-changes.enabled is "true", then SubscriptionRenewalJob when
 * support-core.jobs.renew-subscriptions.enabled is "true". A missing flag means off; with both off this
 * configuration is not loaded, and scheduling (enabled here and nowhere else) does not exist.
 *
 * Plan changes go first so a due downgrade is applied before its subscription is renewed (renewal also
 * waits on its own while such a change is still SCHEDULED). A fixed delay never overlaps runs on one
 * instance; several instances are safe because both jobs claim rows with FOR UPDATE SKIP LOCKED.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Conditional(ScheduledJobs.AnyJobEnabled.class)
public class ScheduledJobs {

	static final String PLAN_CHANGES = "support-core.jobs.apply-scheduled-plan-changes.enabled";

	static final String RENEWALS = "support-core.jobs.renew-subscriptions.enabled";

	/** Loads this configuration when at least one job's flag is "true". */
	static class AnyJobEnabled extends AnyNestedCondition {

		AnyJobEnabled() {
			super(ConfigurationPhase.REGISTER_BEAN);
		}

		@ConditionalOnProperty(name = PLAN_CHANGES, havingValue = "true")
		static class PlanChanges {

		}

		@ConditionalOnProperty(name = RENEWALS, havingValue = "true")
		static class Renewals {

		}
	}

	@Bean
	ScheduledJobsRunner scheduledJobsRunner(ScheduledPlanChangeJob planChangeJob, SubscriptionRenewalJob renewalJob,
			@Value("${" + PLAN_CHANGES + ":false}") String planChanges,
			@Value("${" + RENEWALS + ":false}") String renewals) {
		// Exactly "true", as the condition above: a boolean @Value would also take "yes" or "on".
		return new ScheduledJobsRunner(planChangeJob, renewalJob, "true".equalsIgnoreCase(planChanges.trim()),
				"true".equalsIgnoreCase(renewals.trim()));
	}

	/** One timed call of each enabled job. A failed job is logged and never rethrown; the other still runs. */
	public static class ScheduledJobsRunner {

		private static final Logger log = LoggerFactory.getLogger(ScheduledJobsRunner.class);

		private final ScheduledPlanChangeJob planChangeJob;

		private final SubscriptionRenewalJob renewalJob;

		private final boolean planChangesOn;

		private final boolean renewalsOn;

		ScheduledJobsRunner(ScheduledPlanChangeJob planChangeJob, SubscriptionRenewalJob renewalJob,
				boolean planChangesOn, boolean renewalsOn) {
			this.planChangeJob = planChangeJob;
			this.renewalJob = renewalJob;
			this.planChangesOn = planChangesOn;
			this.renewalsOn = renewalsOn;
		}

		@Scheduled(fixedDelayString = "${support-core.jobs.apply-scheduled-plan-changes.delay:PT1M}",
				initialDelayString = "${support-core.jobs.apply-scheduled-plan-changes.initial-delay:PT1M}")
		void run() {
			if (planChangesOn) {
				try {
					var run = planChangeJob.runOnce();
					if (!run.applied().isEmpty() || !run.skipped().isEmpty() || !run.failed().isEmpty()) {
						log.info("scheduled plan changes: {} applied, {} skipped, {} failed", run.applied().size(),
								run.skipped().size(), run.failed().size());
					}
				}
				catch (RuntimeException e) {
					log.error("scheduled plan changes: run failed: {}", e.getClass().getName()); // class only
				}
			}
			if (renewalsOn) {
				try {
					var run = renewalJob.runOnce();
					if (!run.renewed().isEmpty() || !run.declined().isEmpty() || !run.failed().isEmpty()) {
						log.info("subscription renewals: {} renewed, {} declined, {} failed", run.renewed().size(),
								run.declined().size(), run.failed().size());
					}
				}
				catch (RuntimeException e) {
					log.error("subscription renewals: run failed: {}", e.getClass().getName()); // class only
				}
			}
		}
	}
}
