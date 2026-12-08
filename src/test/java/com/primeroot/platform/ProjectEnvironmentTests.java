package com.primeroot.platform;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import static org.assertj.core.api.Assertions.assertThat;

class ProjectEnvironmentTests {
	@Test
	void projectSettingsAreUsedInsteadOfOtherProjectsAliases() throws IOException {
		var variables = legacyVariables();
		variables.putAll(Map.of(
			"PRIMEROOT_DB_URL", "jdbc:postgresql://localhost/primeroot_test",
			"PRIMEROOT_DB_USERNAME", "primeroot-test-user",
			"PRIMEROOT_DB_PASSWORD", "primeroot-test-password",
			"PRIMEROOT_KEYCLOAK_ISSUER_URI", "http://localhost:8081/realms/test",
			"PRIMEROOT_KEYCLOAK_CLIENT_ID", "primeroot-test-client",
			"PRIMEROOT_KEYCLOAK_CLIENT_SECRET", "primeroot-test-secret",
			"PRIMEROOT_CHAT_ENABLED", "true",
			"PRIMEROOT_AZURE_OPENAI_BASE_URL", "https://example.openai.azure.com/openai/v1/",
			"PRIMEROOT_AZURE_OPENAI_API_KEY", "primeroot-test-key",
			"PRIMEROOT_AZURE_OPENAI_DEPLOYMENT", "primeroot-test-model"));
		var environment = environment(variables);
		assertThat(environment.getProperty("spring.datasource.url")).isEqualTo(variables.get("PRIMEROOT_DB_URL"));
		assertThat(environment.getProperty("spring.datasource.username")).isEqualTo("primeroot-test-user");
		assertThat(environment.getProperty("spring.datasource.password")).isEqualTo("primeroot-test-password");
		assertThat(environment.getProperty("spring.security.oauth2.client.provider.keycloak.issuer-uri"))
			.isEqualTo(variables.get("PRIMEROOT_KEYCLOAK_ISSUER_URI"));
		assertThat(environment.getProperty("spring.security.oauth2.client.registration.keycloak.client-id"))
			.isEqualTo("primeroot-test-client");
		assertThat(environment.getProperty("spring.security.oauth2.client.registration.keycloak.client-secret"))
			.isEqualTo("primeroot-test-secret");
		assertThat(environment.getProperty("platform.chat.enabled", Boolean.class)).isTrue();
		assertThat(environment.getProperty("spring.ai.openai.base-url"))
			.isEqualTo(variables.get("PRIMEROOT_AZURE_OPENAI_BASE_URL"));
		assertThat(environment.getProperty("spring.ai.openai.api-key")).isEqualTo("primeroot-test-key");
		assertThat(environment.getProperty("spring.ai.openai.chat.model")).isEqualTo("primeroot-test-model");
	}

	@Test
	void unrelatedLegacySecretsAreNotFallbacksForMissingProjectSettings() throws IOException {
		var environment = environment(legacyVariables());
		assertThat(environment.getProperty("spring.datasource.url")).doesNotContain("other_project");
		assertThat(environment.getProperty("spring.datasource.password")).isEmpty();
		assertThat(environment.getProperty("spring.security.oauth2.client.registration.keycloak.client-secret")).isEmpty();
		assertThat(environment.getProperty("spring.ai.openai.api-key")).isEmpty();
		assertThat(environment.getProperty("platform.chat.enabled", Boolean.class)).isFalse();
	}

	private Map<String, Object> legacyVariables() {
		return new HashMap<>(Map.of(
			"DB_URL", "jdbc:postgresql://localhost/other_project",
			"DB_USERNAME", "other-project-user", "DB_PASSWORD", "other-project-password",
			"KEYCLOAK_ISSUER_URI", "http://localhost:8081/realms/other-project",
			"KEYCLOAK_CLIENT_ID", "other-project-client", "KEYCLOAK_CLIENT_SECRET", "other-project-secret",
			"AZURE_OPENAI_BASE_URL", "https://other.example.com/openai/v1/",
			"AZURE_OPENAI_API_KEY", "other-project-key", "AZURE_OPENAI_DEPLOYMENT", "other-project-model"));
	}

	private StandardEnvironment environment(Map<String, Object> variables) throws IOException {
		var environment = new StandardEnvironment();
		var sources = environment.getPropertySources();
		sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
		sources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
			new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
		sources.addLast(new PropertiesPropertySource("application",
			PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"))));
		return environment;
	}
}
