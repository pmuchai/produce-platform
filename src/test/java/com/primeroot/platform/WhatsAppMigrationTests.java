package com.primeroot.platform;

import java.sql.DriverManager;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.assertj.core.api.Assertions.assertThat;

class WhatsAppMigrationTests {
	@Test
	void assistantUpgradePreservesOfflineLinksAndPendingLegacyJobs() throws Exception {
		try (var keeper = DriverManager.getConnection(
				"jdbc:h2:mem:whatsapp-assistant-upgrade-" + UUID.randomUUID() + ";MODE=PostgreSQL", "sa", "")) {
			var source = new SingleConnectionDataSource(keeper, true);
			Flyway.configure().dataSource(source).target("18").load().migrate();
			var jdbc = new JdbcTemplate(source);
			var user = UUID.randomUUID();
			var link = UUID.randomUUID();
			jdbc.update("""
				INSERT INTO staff_users(id, username, full_name, issuer, subject, active, all_branches, created_at)
				VALUES (?, 'admin', 'Admin', 'https://identity.example.test', 'existing-subject', TRUE, TRUE, CURRENT_TIMESTAMP)
				""", user);
			jdbc.update("""
				INSERT INTO whatsapp_links(staff_id, id, sender, security_version, refresh_token, nonce_hash, linked_at)
				VALUES (?, ?, '254700000001', 0, 'existing-encrypted-offline-grant', 'existing-nonce-hash', CURRENT_TIMESTAMP)
				""", user, link);
			jdbc.update("""
				INSERT INTO whatsapp_messages(id, sender, command, link_id, sent_at, received_at, status, available_at)
				VALUES ('legacy-job', '254700000001', 'TODAY', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'PENDING', CURRENT_TIMESTAMP)
				""", link);
			var beforeLink = jdbc.queryForMap("SELECT * FROM whatsapp_links");
			var beforeJob = jdbc.queryForMap("SELECT id, sender, command, link_id, status, attempts FROM whatsapp_messages");

			Flyway.configure().dataSource(source).load().migrate();

			assertThat(jdbc.queryForMap("SELECT * FROM whatsapp_links")).isEqualTo(beforeLink);
			assertThat(jdbc.queryForMap("SELECT id, sender, command, link_id, status, attempts FROM whatsapp_messages")).isEqualTo(beforeJob);
			assertThat(jdbc.queryForObject("SELECT encrypted_question FROM whatsapp_messages", String.class)).isNull();
			jdbc.update("UPDATE whatsapp_messages SET command = 'CHAT', encrypted_question = 'encrypted-question' WHERE id = 'legacy-job'");
			assertThat(jdbc.queryForObject("SELECT encrypted_question FROM whatsapp_messages", String.class)).isEqualTo("encrypted-question");
		}
	}
}
