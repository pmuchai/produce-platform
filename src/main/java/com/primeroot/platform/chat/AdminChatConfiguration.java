package com.primeroot.platform.chat;

import java.net.URI;
import java.time.Duration;

import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "platform.chat.enabled", havingValue = "true")
public class AdminChatConfiguration {
	@Bean
	OpenAiChatModel adminChatModel(Environment environment) {
		var endpoint = required(environment, "spring.ai.openai.base-url", "PRIMEROOT_AZURE_OPENAI_BASE_URL");
		var key = required(environment, "spring.ai.openai.api-key", "PRIMEROOT_AZURE_OPENAI_API_KEY");
		var deployment = required(environment, "spring.ai.openai.chat.model", "PRIMEROOT_AZURE_OPENAI_DEPLOYMENT");
		var uri = URI.create(endpoint);
		boolean loopback = "localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost()) || "[::1]".equals(uri.getHost());
		if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
				|| !("https".equals(uri.getScheme()) || loopback && "http".equals(uri.getScheme()))
				|| !uri.getPath().replaceAll("/+$", "").equals("/openai/v1")) {
			throw new IllegalArgumentException("Admin chat requires an HTTPS Azure OpenAI base URL ending in /openai/v1/ (HTTP loopback is allowed for tests).");
		}
		return OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
			.baseUrl(endpoint).apiKey(key).model(deployment)
			.microsoftFoundry(false).timeout(Duration.ofSeconds(20)).maxRetries(0)
			.maxCompletionTokens(1200).store(false).build()).build();
	}

	private String required(Environment environment, String property, String alias) {
		var value = environment.getProperty(property, environment.getProperty(alias, ""));
		if (value.isBlank()) throw new IllegalArgumentException("Admin chat requires " + property + " or " + alias);
		return value.strip();
	}
}
