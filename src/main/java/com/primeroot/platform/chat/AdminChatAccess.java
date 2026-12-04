package com.primeroot.platform.chat;

import java.util.Set;

import com.primeroot.platform.access.AccessService;
import com.primeroot.platform.access.Permission;
import org.springframework.stereotype.Service;

@Service
public class AdminChatAccess {
	private final AccessService access;

	public AdminChatAccess(AccessService access) {
		this.access = access;
	}

	public static boolean allowed(boolean allBranches, Set<Permission> permissions) {
		return allBranches && permissions.containsAll(Set.of(
			Permission.USER_MANAGE, Permission.STOCK_VIEW, Permission.PROFIT_VIEW));
	}

	public void requireAdmin() {
		access.requireGlobalPermission(Permission.USER_MANAGE);
		access.requirePermission(Permission.STOCK_VIEW);
		access.requirePermission(Permission.PROFIT_VIEW);
	}
}
