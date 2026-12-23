package com.rapportai.core.testsupport;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * One Postgres container for all integration tests in the JVM, built exactly like docker-compose:
 * same image, same init script, and the application connects as the non-superuser support_core role.
 */
public abstract class PostgresContainerSupport {

	private static final String CORE_PASSWORD = "core-test-pw";

	protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
			DockerImageName.parse("pgvector/pgvector:0.8.0-pg16").asCompatibleSubstituteFor("postgres"))
		.withEnv("SUPPORT_CORE_DB_PASSWORD", CORE_PASSWORD)
		.withEnv("AGENT_DB_PASSWORD", "agent-test-pw")
		.withCopyFileToContainer(
				MountableFile.forHostPath("../../services/db/init/00-databases.sh", 0755),
				"/docker-entrypoint-initdb.d/00-databases.sh");

	static {
		// Started once and shared; Testcontainers removes it when the JVM exits.
		POSTGRES.start();
	}

	@DynamicPropertySource
	static void datasource(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", () -> "jdbc:postgresql://%s:%d/support_core"
			.formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432)));
		registry.add("spring.datasource.username", () -> "support_core");
		registry.add("spring.datasource.password", () -> CORE_PASSWORD);
		registry.add("support-core.service-api-key", () -> SERVICE_API_KEY);
		registry.add("support-core.approver-api-key", () -> APPROVER_API_KEY);
		registry.add("support-core.jobs.apply-scheduled-plan-changes.enabled", () -> "false"); // tests call runOnce()
		registry.add("support-core.jobs.renew-subscriptions.enabled", () -> "false"); // tests call runOnce()
	}

	/** Shared secret a person's tool sends in X-Approver-Key to approve or reject; test value only. */
	protected static final String APPROVER_API_KEY = "test-approver-key";

	/** Shared secret agent-service must send in X-Service-Key; test value only. */
	protected static final String SERVICE_API_KEY = "test-service-key";
}
