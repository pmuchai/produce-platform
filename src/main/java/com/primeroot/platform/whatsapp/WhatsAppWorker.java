package com.primeroot.platform.whatsapp;

import java.time.ZoneOffset;
import java.util.List;

import com.primeroot.platform.audit.AuditEvent;
import com.primeroot.platform.audit.AuditRepository;
import com.primeroot.platform.chat.AdminChatAccess;
import com.primeroot.platform.chat.AdminChatService;
import com.primeroot.platform.security.StaffPrincipal;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@ConditionalOnProperty(name = "platform.whatsapp.enabled", havingValue = "true")
public class WhatsAppWorker {
	private final WhatsAppProperties properties;
	private final WhatsAppStore store;
	private final WhatsAppAuthorization authorization;
	private final WhatsAppLinkService links;
	private final AdminChatAccess admin;
	private final ObjectProvider<AdminChatService> chat;
	private final WhatsAppCrypto crypto;
	private final AuditRepository audit;
	private final WhatsAppTransport transport;

	public WhatsAppWorker(WhatsAppProperties properties, WhatsAppStore store, WhatsAppAuthorization authorization,
			WhatsAppLinkService links, AdminChatAccess admin, ObjectProvider<AdminChatService> chat,
			WhatsAppCrypto crypto, WhatsAppTransport transport, AuditRepository audit) {
		this.properties = properties;
		this.store = store;
		this.authorization = authorization;
		this.links = links;
		this.admin = admin;
		this.chat = chat;
		this.crypto = crypto;
		this.audit = audit;
		this.transport = transport;
	}

	@Scheduled(fixedDelayString = "${platform.whatsapp.poll-delay:1000}")
	public void poll() {
		if (properties.workerEnabled()) processOne();
	}

	@Scheduled(fixedDelay = 86_400_000)
	public void purge() {
		if (properties.workerEnabled()) store.purge();
	}

	public boolean processOne() {
		var next = store.claim();
		if (next.isEmpty()) return false;
		var message = next.get();
		var previous = SecurityContextHolder.getContext();
		StaffPrincipal principal = null;
		try {
			String reply;
			if ("LINK".equals(message.command())) {
				reply = links.verify(message.challengeHash(), message.sender());
			}
			else if ("HELP".equals(message.command())) {
				reply = "Prime Root admin assistant: ask naturally about current stock, sales or profit, "
					+ "for example \"Stock at hand\", \"Onion stock in MAIN\", \"Sales yesterday\" or \"Profit this month\". "
					+ "Dates use UTC. Read-only. To link or renew offline access, open WhatsApp in Prime Root.";
			}
			else {
				try {
					principal = authorization.authenticate(message.sender(), message.linkId());
					var context = SecurityContextHolder.createEmptyContext();
					context.setAuthentication(new OAuth2AuthenticationToken(principal, principal.getAuthorities(), "keycloak"));
					SecurityContextHolder.setContext(context);
					admin.requireAdmin();
					var service = chat.getIfAvailable();
					var question = message.encryptedQuestion() == null ? legacyQuestion(message.command())
						: crypto.decryptQuestion(message.id(), message.sender(), message.encryptedQuestion());
					if (service == null) reply = "The reporting assistant is not enabled. Ask your administrator to enable chat and check its configuration.";
					else if (question == null) reply = "Please resend your reporting question.";
					else {
						var result = service.answer(question, List.of(), message.sentAt().atZone(ZoneOffset.UTC).toLocalDate());
						reply = result.answer();
						if (!result.toolsUsed().isEmpty()) audit.save(new AuditEvent(principal.getStaffId(),
							"WHATSAPP_REPORT_QUERIED", "USER", principal.getStaffId()));
					}
					if (!authorization.stillLinked(message.sender(), message.linkId(), principal)) throw WhatsAppOidcClient.denied();
				}
				catch (AccessDeniedException exception) {
					reply = "Admin reporting access is unavailable. Check your admin permissions, or sign in "
						+ "to Prime Root and renew WhatsApp linking if access expired or was revoked.";
					principal = null;
				}
				catch (ResponseStatusException exception) {
					reply = exception.getStatusCode().value() == 429
						? "The reporting assistant is busy. Please try again shortly."
						: "The reporting assistant could not complete your question. Please try again or narrow the product, branch or date range.";
				}
			}
			if (store.sending(message)) {
				if (principal == null) transport.send(message.sender(), reply);
				else authorization.dispatchIfStillLinked(message.sender(), message.linkId(), principal, reply,
					finalReply -> transport.send(message.sender(), finalReply));
				store.finish(message, "SENT");
			}
		}
		catch (WhatsAppOidcClient.TemporarilyUnavailable exception) {
			store.finish(message, message.attempts() < 3 ? "PENDING" : "FAILED");
		}
		catch (WhatsAppTransport.DeliveryFailure exception) {
			store.finish(message, exception.uncertain ? "UNCERTAIN"
				: exception.retryable && message.attempts() < 3 ? "PENDING" : "FAILED");
		}
		catch (RuntimeException exception) {
			store.finish(message, "FAILED");
			org.slf4j.LoggerFactory.getLogger(WhatsAppWorker.class).warn("WhatsApp request failed; inspect queue status and configuration");
		}
		finally {
			SecurityContextHolder.setContext(previous);
		}
		return true;
	}

	private static String legacyQuestion(String command) {
		return switch (command) {
			case "STOCK" -> "Current stock on hand";
			case "TODAY" -> "Sales today";
			case "YESTERDAY" -> "Sales yesterday";
			case "WEEK" -> "Sales this week";
			default -> null;
		};
	}
}
