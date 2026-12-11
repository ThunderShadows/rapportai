package com.rapportai.core.common;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Startup refuses an approver key that is missing, blank, or the same as the service key. */
class ApproverKeyFilterTest {

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = { "", "   " })
	void missingOrBlankApproverKeyFailsStartup(String approverKey) {
		assertThatThrownBy(() -> new ApproverKeyFilter("service-key", approverKey))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("approver-api-key");
	}

	@Test
	void approverKeyEqualToTheServiceKeyFailsStartup() {
		assertThatThrownBy(() -> new ApproverKeyFilter("same-key", "same-key"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("must differ");
	}

	@Test
	void distinctKeysStart() {
		assertThatNoException().isThrownBy(() -> new ApproverKeyFilter("service-key", "approver-key"));
	}
}
