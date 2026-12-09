package com.primeroot.platform.chat;

import java.util.Set;

import com.primeroot.platform.access.AccessService;
import com.primeroot.platform.access.Permission;
import com.primeroot.platform.security.StaffPrincipal;
import org.springframework.stereotype.Service;

@Service
public class AdminChatAccess {
	private static final Set<Permission> REQUIRED = Set.of(Permission.USER_MANAGE, Permission.STOCK_VIEW, Permission.PROFIT_VIEW);
	private final AccessService access;

	public AdminChatAccess(AccessService access) {
		this.access = access;
	}

	public static boolean allowed(boolean allBranches, Set<Permission> permissions) {
		return allBranches && permissions.containsAll(REQUIRED);
	}

	public static boolean allowed(boolean allBranches, StaffPrincipal principal) {
		return allowed(allBranches, REQUIRED.stream().filter(permission -> principal.getAuthorities().stream()
			.anyMatch(authority -> authority.getAuthority().equals(permission.name())))
			.collect(java.util.stream.Collectors.toSet()));
	}

	public void requireAdmin() {
		access.requireGlobalPermission(Permission.USER_MANAGE);
		access.requirePermission(Permission.STOCK_VIEW);
		access.requirePermission(Permission.PROFIT_VIEW);
	}
}
