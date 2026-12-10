package com.primeroot.platform.security;

import java.time.Duration;

import com.primeroot.platform.access.StaffUserRepository;
import com.primeroot.platform.whatsapp.WhatsAppOfflineAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.web.AuthenticatedPrincipalOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

@Configuration
public class SecurityConfiguration {
	@Bean
	ConditionalAuthorizedClientService authorizedClientService() {
		return new ConditionalAuthorizedClientService();
	}

	@Bean
	OAuth2AuthorizedClientRepository authorizedClientRepository(ConditionalAuthorizedClientService clients) {
		var shared = new AuthenticatedPrincipalOAuth2AuthorizedClientRepository(clients);
		var session = new HttpSessionOAuth2AuthorizedClientRepository();
		return new OAuth2AuthorizedClientRepository() {
			private OAuth2AuthorizedClientRepository delegate(String registrationId) {
				return WhatsAppOfflineAccess.REGISTRATION_ID.equals(registrationId) ? session : shared;
			}

			@Override
			public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String registrationId,
					Authentication principal, HttpServletRequest request) {
				return delegate(registrationId).loadAuthorizedClient(registrationId, principal, request);
			}

			@Override
			public void saveAuthorizedClient(OAuth2AuthorizedClient client, Authentication principal,
					HttpServletRequest request, HttpServletResponse response) {
				delegate(client.getClientRegistration().getRegistrationId()).saveAuthorizedClient(client, principal, request, response);
			}

			@Override
			public void removeAuthorizedClient(String registrationId, Authentication principal,
					HttpServletRequest request, HttpServletResponse response) {
				delegate(registrationId).removeAuthorizedClient(registrationId, principal, request, response);
			}
		};
	}

	@Bean
	OAuth2UserService<OidcUserRequest, OidcUser> staffOidcUserService(OidcStaffService staff) {
		var delegate = new OidcUserService();
		delegate.setRetrieveUserInfo(request -> false);
		return request -> staff.approve(delegate.loadUser(request));
	}

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http, StaffUserRepository staff,
			SecurityErrorWriter errors, ClientRegistrationRepository registrations,
			OAuth2UserService<OidcUserRequest, OidcUser> staffOidcUserService,
			OAuth2AuthorizedClientRepository authorizedClients,
			ObjectProvider<WhatsAppOfflineAccess> whatsapp,
			@Value("${platform.security.maximum-authentication-age:PT5M}") Duration maximumAge) throws Exception {
		var defaultResolver = new DefaultOAuth2AuthorizationRequestResolver(registrations, "/oauth2/authorization");
		defaultResolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
		var signInResolver = new DefaultOAuth2AuthorizationRequestResolver(registrations, "/oauth2/authorization");
		signInResolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce()
			.andThen(builder -> builder.additionalParameters(parameters -> parameters.put("prompt", "login"))));
		var offlineResolver = new DefaultOAuth2AuthorizationRequestResolver(registrations, "/oauth2/authorization");
		offlineResolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce()
			.andThen(builder -> builder.additionalParameters(parameters -> parameters.put("prompt", "login consent"))));
		var resolver = new OAuth2AuthorizationRequestResolver() {
			private OAuth2AuthorizationRequestResolver delegate(HttpServletRequest request, String registrationId) {
				if (WhatsAppOfflineAccess.REGISTRATION_ID.equals(registrationId)) {
					var offline = whatsapp.getIfAvailable();
					if (offline == null || !offline.pending(request)) {
						throw new OAuth2AuthenticationException(new OAuth2Error("access_denied"));
					}
					return offlineResolver;
				}
				return "login".equals(request.getParameter("prompt")) ? signInResolver : defaultResolver;
			}

			@Override
			public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
				var offline = ("/oauth2/authorization/" + WhatsAppOfflineAccess.REGISTRATION_ID).equals(request.getServletPath());
				return delegate(request, offline ? WhatsAppOfflineAccess.REGISTRATION_ID : null).resolve(request);
			}

			@Override
			public OAuth2AuthorizationRequest resolve(HttpServletRequest request, String registrationId) {
				return delegate(request, registrationId).resolve(request, registrationId);
			}
		};
		var logout = new OidcClientInitiatedLogoutSuccessHandler(registrations);
		logout.setPostLogoutRedirectUri("{baseUrl}/");
		http
			.csrf(csrf -> csrf.ignoringRequestMatchers(request -> "POST".equals(request.getMethod())
				&& "/api/whatsapp/webhook".equals(request.getServletPath())))
			.authorizeHttpRequests(authorize -> authorize
				.requestMatchers(HttpMethod.GET, "/api/whatsapp/webhook").permitAll()
				.requestMatchers(HttpMethod.POST, "/api/whatsapp/webhook").permitAll()
				.requestMatchers(HttpMethod.GET, "/", "/login", "/access-pending", "/actuator/health", "/api/auth/csrf",
					"/assets/app.css", "/assets/app.js", "/assets/dashboard.js", "/assets/admin-chat.js", "/assets/admin-chat.css", "/assets/icons.svg", "/assets/prime-root-mark.svg",
					"/assets/produce-distribution.svg").permitAll()
				.requestMatchers("/oauth2/authorization/keycloak", "/login/oauth2/code/keycloak",
					"/oauth2/authorization/keycloak-whatsapp", "/login/oauth2/code/keycloak-whatsapp").permitAll()
				.requestMatchers("/home", "/ui/**", "/api/**").authenticated()
				.anyRequest().denyAll())
			.requestCache(cache -> cache.disable())
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
			.oauth2Login(login -> login
				.loginPage("/login")
				.authorizedClientRepository(authorizedClients)
				.authorizationEndpoint(endpoint -> endpoint.authorizationRequestResolver(resolver))
				.userInfoEndpoint(endpoint -> endpoint.oidcUserService(staffOidcUserService))
				.successHandler((request, response, authentication) -> {
					if (authentication instanceof OAuth2AuthenticationToken token
							&& WhatsAppOfflineAccess.REGISTRATION_ID.equals(token.getAuthorizedClientRegistrationId())) {
						var offline = whatsapp.getIfAvailable();
						if (offline == null || !offline.complete(request, response, authentication)) {
							SecurityContextHolder.clearContext();
							var session = request.getSession(false);
							if (session != null) session.invalidate();
							errors.write(request, response, HttpStatus.FORBIDDEN,
								"Offline WhatsApp authorization was not granted for the same staff account");
							return;
						}
						response.sendRedirect(request.getContextPath() + "/ui/whatsapp");
					}
					else response.sendRedirect(request.getContextPath() + "/home");
				})
				.failureHandler((request, response, exception) -> {
					if (exception instanceof OAuth2AuthenticationException oauth
							&& "staff_approval_pending".equals(oauth.getError().getErrorCode())) {
						response.sendRedirect(request.getContextPath() + "/access-pending");
					}
					else {
						errors.write(request, response,
							exception instanceof OAuth2AuthenticationException oauth
								&& "access_denied".equals(oauth.getError().getErrorCode())
									? HttpStatus.FORBIDDEN : HttpStatus.UNAUTHORIZED,
							"OIDC login failed or staff access is not approved");
					}
				}))
			.logout(config -> config.logoutUrl("/api/auth/logout").logoutSuccessHandler(logout))
			.exceptionHandling(exceptions -> exceptions
				.authenticationEntryPoint((request, response, exception) -> {
					if ("/home".equals(request.getServletPath()) || request.getServletPath().startsWith("/ui/")) {
						response.sendRedirect(request.getContextPath() + "/oauth2/authorization/keycloak");
					}
					else {
						errors.write(request, response, HttpStatus.UNAUTHORIZED, "Sign in through Keycloak");
					}
				})
				.accessDeniedHandler((request, response, exception) -> {
					var authentication = SecurityContextHolder.getContext().getAuthentication();
					if ("POST".equals(request.getMethod()) && "/api/auth/logout".equals(request.getServletPath())
							&& (authentication == null || !(authentication.getPrincipal() instanceof StaffPrincipal))) {
						response.sendRedirect(request.getContextPath() + "/login");
					}
					else {
						errors.write(request, response, HttpStatus.FORBIDDEN, "Access denied or CSRF token missing or invalid");
					}
				}))
			.addFilterBefore(new SessionValidationFilter(staff, errors, maximumAge), AuthorizationFilter.class);
		return http.build();
	}
}
