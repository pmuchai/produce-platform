package com.primeroot.platform.whatsapp;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class WhatsAppPropertiesTests {
	@Test
	void applicationPropertiesBindProjectPrefixedWhatsAppVariables() throws Exception {
		var environment = new MockEnvironment()
			.withProperty("PRIMEROOT_WHATSAPP_ENABLED", "true")
			.withProperty("PRIMEROOT_WHATSAPP_APP_SECRET", "0123456789abcdef0123456789abcdef")
			.withProperty("PRIMEROOT_WHATSAPP_VERIFY_TOKEN", "test-only-verification-token-32-characters")
			.withProperty("PRIMEROOT_WHATSAPP_ACCESS_TOKEN", "test-only-meta-token")
			.withProperty("PRIMEROOT_WHATSAPP_PHONE_NUMBER_ID", "123456789")
			.withProperty("PRIMEROOT_WHATSAPP_BUSINESS_NUMBER", "254700000000")
			.withProperty("PRIMEROOT_WHATSAPP_API_VERSION", "v24.0")
			.withProperty("PRIMEROOT_WHATSAPP_ENCRYPTION_KEY", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
		environment.getPropertySources().addLast(new ResourcePropertySource("classpath:application.properties"));
		var properties = Binder.get(environment)
			.bind("platform.whatsapp", Bindable.of(WhatsAppProperties.class)).get();
		assertThat(environment.getProperty("platform.whatsapp.enabled", Boolean.class)).isTrue();
		assertThat(properties).isEqualTo(new WhatsAppProperties(
			"0123456789abcdef0123456789abcdef", "test-only-verification-token-32-characters",
			"test-only-meta-token", "123456789", "254700000000", "v24.0",
			"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", true));
	}

	@Test
	void documentedEnvironmentVariablesBindAndEnableTheWorkerWithoutExposingCredentials() {
		var environment = new SystemEnvironmentPropertySource("systemEnvironment", Map.of(
			"PLATFORM_WHATSAPP_APPSECRET", "0123456789abcdef0123456789abcdef",
			"PLATFORM_WHATSAPP_VERIFYTOKEN", "test-only-verification-token-32-characters",
			"PLATFORM_WHATSAPP_ACCESSTOKEN", "test-only-meta-token",
			"PLATFORM_WHATSAPP_PHONENUMBERID", "123456789",
			"PLATFORM_WHATSAPP_BUSINESSNUMBER", "254700000000",
			"PLATFORM_WHATSAPP_APIVERSION", "v24.0",
			"PLATFORM_WHATSAPP_ENCRYPTIONKEY", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="));
		var properties = new Binder(ConfigurationPropertySources.from(environment))
			.bind("platform.whatsapp", Bindable.of(WhatsAppProperties.class)).get();
		assertThat(properties.workerEnabled()).isTrue();
		assertThat(properties.phoneNumberId()).isEqualTo("123456789");
		assertThat(properties.toString()).doesNotContain(properties.appSecret(), properties.accessToken(), properties.encryptionKey());
	}
}
