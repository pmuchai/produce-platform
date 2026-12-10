package com.primeroot.platform.whatsapp;

import java.time.Instant;
import java.util.UUID;

import com.primeroot.platform.access.AccessService;
import com.primeroot.platform.chat.AdminChatAccess;
import com.primeroot.platform.security.StaffPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@ConditionalOnProperty(name = "platform.whatsapp.enabled", havingValue = "true")
public class WhatsAppOfflineAccess {
	public static final String REGISTRATION_ID = "keycloak-whatsapp";
	private static final String PENDING = WhatsAppOfflineAccess.class.getName() + ".pending";
	private static final String READY = WhatsAppOfflineAccess.class.getName() + ".ready";
	private final AccessService access;
	private final OAuth2AuthorizedClientRepository clients;
	private final AdminChatAccess admin;

	private record Pending(UUID staffId, Instant expiresAt) {}
	private record Ready(UUID staffId, Instant expiresAt, OAuth2AuthorizedClient client) {
		@Override public String toString() { return "Ready[credentials redacted]"; }
	}

	public WhatsAppOfflineAccess(AccessService access, OAuth2AuthorizedClientRepository clients, AdminChatAccess admin) {
		this.access = access;
		this.clients = clients;
		this.admin = admin;
	}

	public void begin(HttpServletRequest request) {
		admin.requireAdmin();
		var user = access.currentUser();
		clear(request);
		request.getSession().setAttribute(PENDING, new Pending(user.getId(), Instant.now().plusSeconds(600)));
	}

	public boolean pending(HttpServletRequest request) {
		var session = request.getSession(false);
		return session != null && session.getAttribute(PENDING) instanceof Pending pending
			&& Instant.now().isBefore(pending.expiresAt())
			&& SecurityContextHolder.getContext().getAuthentication() != null
			&& SecurityContextHolder.getContext().getAuthentication().getPrincipal() instanceof StaffPrincipal principal
			&& pending.staffId().equals(principal.getStaffId());
	}

	public boolean complete(HttpServletRequest request, HttpServletResponse response, Authentication authentication) {
		var session = request.getSession(false);
		var pending = session == null ? null : session.getAttribute(PENDING);
		if (session != null) session.removeAttribute(PENDING);
		OAuth2AuthorizedClient client = clients.loadAuthorizedClient(REGISTRATION_ID, authentication, request);
		clients.removeAuthorizedClient(REGISTRATION_ID, authentication, request, response);
		if (!(pending instanceof Pending expected) || !Instant.now().isBefore(expected.expiresAt())
				|| !(authentication.getPrincipal() instanceof StaffPrincipal principal)
				|| !expected.staffId().equals(principal.getStaffId()) || !offline(client)) return false;
		session.setAttribute(READY, new Ready(principal.getStaffId(), Instant.now().plusSeconds(600), client));
		return true;
	}

	public boolean ready(HttpServletRequest request) {
		var session = request.getSession(false);
		var authentication = SecurityContextHolder.getContext().getAuthentication();
		return session != null && session.getAttribute(READY) instanceof Ready ready
			&& Instant.now().isBefore(ready.expiresAt()) && offline(ready.client())
			&& authentication instanceof OAuth2AuthenticationToken token
			&& REGISTRATION_ID.equals(token.getAuthorizedClientRegistrationId())
			&& token.getPrincipal() instanceof StaffPrincipal principal
			&& ready.staffId().equals(principal.getStaffId());
	}

	public OAuth2AuthorizedClient grant(HttpServletRequest request) {
		if (!ready(request)) throw new ResponseStatusException(HttpStatus.CONFLICT,
			"Authorize offline WhatsApp access before confirming your number");
		return ((Ready) request.getSession(false).getAttribute(READY)).client();
	}

	public void clear(HttpServletRequest request) {
		var session = request.getSession(false);
		if (session != null) {
			session.removeAttribute(PENDING);
			session.removeAttribute(READY);
		}
	}

	private static boolean offline(OAuth2AuthorizedClient client) {
		return client != null && REGISTRATION_ID.equals(client.getClientRegistration().getRegistrationId())
			&& client.getRefreshToken() != null && client.getAccessToken().getScopes().contains("offline_access");
	}
}
