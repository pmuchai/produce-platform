package com.primeroot.platform.whatsapp;

import java.time.LocalDate;
import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "platform.whatsapp.enabled", havingValue = "true")
public class WhatsAppController {
	private final WhatsAppLinkService links;
	private final SalesSummaryTool tool;
	private final WhatsAppOfflineAccess offline;

	public WhatsAppController(WhatsAppLinkService links, SalesSummaryTool tool, WhatsAppOfflineAccess offline) {
		this.links = links;
		this.tool = tool;
		this.offline = offline;
	}

	public record Confirm(@NotNull UUID challengeId) {}

	@PostMapping("/api/whatsapp/link/offline-access")
	public ResponseEntity<Void> authorizeOffline(HttpServletRequest request) {
		offline.begin(request);
		return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(request.getContextPath()
			+ "/oauth2/authorization/" + WhatsAppOfflineAccess.REGISTRATION_ID)).build();
	}

	@GetMapping("/api/whatsapp/link")
	public WhatsAppLinkService.Status status() { return links.status(); }

	@PostMapping("/api/whatsapp/link/challenges")
	public WhatsAppLinkService.Created create() { return links.create(); }

	@PostMapping("/api/whatsapp/link/confirm")
	public WhatsAppLinkService.Status confirm(@Valid @RequestBody Confirm request,
			HttpServletRequest servletRequest) {
		var status = links.confirm(request.challengeId(), offline.grant(servletRequest));
		offline.clear(servletRequest);
		return status;
	}

	@DeleteMapping("/api/whatsapp/link")
	public WhatsAppLinkService.Status unlink(HttpServletRequest request) {
		var status = links.unlink();
		offline.clear(request);
		return status;
	}

	@GetMapping("/api/whatsapp/sales-summary")
	public SalesSummaryTool.Summary summary(@RequestParam(required = false) UUID branchId,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
		return tool.execute(startDate, endDate, branchId);
	}
}
