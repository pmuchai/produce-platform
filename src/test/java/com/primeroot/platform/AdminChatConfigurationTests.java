package com.primeroot.platform;

import com.primeroot.platform.chat.AdminChatConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class AdminChatConfigurationTests {
	private final ApplicationContextRunner context = new ApplicationContextRunner()
		.withUserConfiguration(AdminChatConfiguration.class)
		.withPropertyValues("PRIMEROOT_AZURE_OPENAI_API_KEY=", "PRIMEROOT_AZURE_OPENAI_DEPLOYMENT=", "PRIMEROOT_AZURE_OPENAI_BASE_URL=");

	@Test
	void disabledChatDoesNotNeedCredentialsOrCreateAModel() {
		context.run(application -> assertThat(application).hasNotFailed().doesNotHaveBean(OpenAiChatModel.class));
	}

	@Test
	void enabledChatRejectsMissingConfiguration() {
		context.withPropertyValues("platform.chat.enabled=true").run(application ->
			assertThat(application).hasFailed().getFailure().hasRootCauseMessage(
				"Admin chat requires spring.ai.openai.base-url or PRIMEROOT_AZURE_OPENAI_BASE_URL"));
	}

	@Test
	void enabledChatRejectsInsecureAndNonV1Endpoints() {
		for (var endpoint : new String[] {"http://example.com/openai/v1/", "https://example.com/",
				"https://example.com/openai/deployments/test", "https://example.com/openai/v1/?key=not-a-secret"}) {
			context.withPropertyValues("platform.chat.enabled=true", "spring.ai.openai.base-url=" + endpoint,
				"spring.ai.openai.api-key=not-a-real-azure-key", "spring.ai.openai.chat.model=test-deployment")
				.run(application -> {
					assertThat(application).hasFailed();
					assertThat(application.getStartupFailure()).rootCause()
						.hasMessageContaining("requires an HTTPS Azure OpenAI base URL")
						.hasMessageNotContaining("not-a-secret");
				});
		}
	}
}
