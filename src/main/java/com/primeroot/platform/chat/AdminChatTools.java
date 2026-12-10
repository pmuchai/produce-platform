package com.primeroot.platform.chat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.primeroot.platform.access.Branch;
import com.primeroot.platform.access.BranchRepository;
import com.primeroot.platform.finance.NetProfitReport;
import com.primeroot.platform.finance.NetProfitService;
import com.primeroot.platform.inventory.InventoryService;
import com.primeroot.platform.ui.DashboardPeriod;
import com.primeroot.platform.whatsapp.SalesSummaryTool;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class AdminChatTools {
	private final AdminChatAccess access;
	private final BranchRepository branches;
	private final InventoryService inventory;
	private final NetProfitService profit;
	private final SalesSummaryTool sales;

	public AdminChatTools(AdminChatAccess access, BranchRepository branches, InventoryService inventory, NetProfitService profit,
			SalesSummaryTool sales) {
		this.access = access;
		this.branches = branches;
		this.inventory = inventory;
		this.profit = profit;
		this.sales = sales;
	}

	@Tool(description = "Read current physical stock on hand, not historical stock, reserved stock, selling prices or a delivery promise. "
		+ "Quantities are separate for each branch/product/base unit. Omit filters for all stock. Ask for clarification if there are too many matches.")
	public Result getStockOnHand(
			@ToolParam(required = false, description = "Product name or code, or null for all products") String productSearch,
			@ToolParam(required = false, description = "Exact branch code or name, or null for all permitted branches") String branchCode) {
		access.requireAdmin();
		var selection = branch(branchCode);
		if (selection.error() != null) return selection.error();
		if (productSearch != null && productSearch.length() > 120) return clarify("Use a product name or code of at most 120 characters.");
		var today = LocalDate.now(ZoneOffset.UTC);
		var snapshot = inventory.snapshot(selection.id(), DashboardPeriod.resolve(today, today), 0);
		var term = productSearch == null ? "" : productSearch.strip().toLowerCase(Locale.ROOT);
		var products = snapshot.products().stream().collect(Collectors.toMap(p -> p.id(), p -> p));
		var branchOptions = snapshot.branches().stream().collect(Collectors.toMap(b -> b.id(), b -> b));
		var branchCodes = branches.findAllByOrderByCode().stream().collect(Collectors.toMap(Branch::getId, Branch::getCode));
		var rows = snapshot.balances().stream().filter(balance -> term.isEmpty()
			|| balance.product().toLowerCase(Locale.ROOT).contains(term)
			|| products.get(balance.productId()).code().toLowerCase(Locale.ROOT).contains(term))
			.map(balance -> new StockRow(branchCodes.get(balance.branchId()), balance.branch(),
				products.get(balance.productId()).code(), balance.product(), balance.current(), balance.baseUnit(),
				balance.lowStock(), products.get(balance.productId()).active(), branchOptions.get(balance.branchId()).active()))
			.toList();
		if (rows.size() > 50) return clarify("More than 50 stock rows match. Specify a product and/or branch.");
		return new Result("ok", rows.isEmpty() ? "No recorded stock balances match these filters."
			: "Current on-hand stock; inactive products or branches are not a promise of availability.",
			new StockResult(today, selection.scope(), rows));
	}

	@Tool(description = "Read sales revenue, COGS, gross profit, operating expenses, net stock losses and net profit. "
		+ "Returns unpaginated totals separated by currency. Unknown costs make profit unavailable, never zero. "
		+ "Purchases of unsold stock are not COGS or operating expenses. Defaults to month-to-date in UTC.")
	public Result getProfitSummary(
			@ToolParam(required = false, description = "Inclusive start date as YYYY-MM-DD. Omit both dates for month-to-date UTC") String startDate,
			@ToolParam(required = false, description = "Inclusive end date as YYYY-MM-DD; not in the future; maximum range 366 days") String endDate,
			@ToolParam(required = false, description = "Exact branch code or name, or null for all permitted branches") String branchCode) {
		access.requireAdmin();
		var selection = branch(branchCode);
		if (selection.error() != null) return selection.error();
		final DashboardPeriod period;
		try {
			var today = LocalDate.now(ZoneOffset.UTC);
			period = blank(startDate) && blank(endDate) ? DashboardPeriod.resolve(today.withDayOfMonth(1), today)
				: DashboardPeriod.resolve(blank(startDate) ? null : LocalDate.parse(startDate),
					blank(endDate) ? null : LocalDate.parse(endDate));
		} catch (DateTimeParseException | ResponseStatusException exception) {
			return clarify("Supply both dates as YYYY-MM-DD, between 1970-01-01 and today UTC, start no later than end, at most 366 days.");
		}
		var report = profit.report(selection.id(), period, 0);
		return new Result("ok", report.totals().isEmpty() ? "No financial events were recorded in this period."
			: "Currencies are separate. A null netProfit means unknown costs, not zero.",
			new ProfitResult(period.start(), period.end(), selection.scope(), report.totals()));
	}

	@Tool(description = "Read net sales (recorded sales less refunds), sale counts and refund counts, not profit. "
		+ "Totals cover all matching records and remain separate by currency. Defaults to today UTC. "
		+ "Resolve relative dates explicitly: yesterday is one UTC day; this week is Monday through today. "
		+ "Requires sales viewing or selling permission in addition to admin chat access.")
	public Result getSalesSummary(
			@ToolParam(required = false, description = "Inclusive start date as YYYY-MM-DD. Omit both dates for today UTC") String startDate,
			@ToolParam(required = false, description = "Inclusive end date as YYYY-MM-DD; not in the future; maximum range 366 days") String endDate,
			@ToolParam(required = false, description = "Exact branch code or name, or null for all permitted branches") String branchCode) {
		access.requireAdmin();
		var selection = branch(branchCode);
		if (selection.error() != null) return selection.error();
		final DashboardPeriod period;
		try {
			var today = LocalDate.now(ZoneOffset.UTC);
			period = blank(startDate) && blank(endDate) ? DashboardPeriod.resolve(today, today)
				: DashboardPeriod.resolve(blank(startDate) ? null : LocalDate.parse(startDate),
					blank(endDate) ? null : LocalDate.parse(endDate));
		} catch (DateTimeParseException | ResponseStatusException exception) {
			return clarify("Supply both dates as YYYY-MM-DD, between 1970-01-01 and today UTC, start no later than end, at most 366 days.");
		}
		var summary = sales.query(period.start(), period.end(), selection.id());
		return new Result("ok", summary.totals().isEmpty() ? "No sales or refunds recorded in this interval."
			: "Net sales are recorded sales less refunds, not profit. Currencies remain separate.", summary);
	}

	private Selection branch(String value) {
		if (value != null && value.length() > 120) return new Selection(null, null, clarify("Use a branch code or name of at most 120 characters."));
		if (blank(value)) {
			return new Selection(null, "All permitted branches", null);
		}
		var visible = branches.findAllByOrderByCode();
		var matches = visible.stream().filter(branch -> branch.getCode().equalsIgnoreCase(value.strip())
			|| branch.getName().equalsIgnoreCase(value.strip())).toList();
		if (matches.size() != 1) {
			var options = visible.stream().limit(30).map(Branch::getCode).collect(Collectors.joining(", "));
			return new Selection(null, null, clarify("Branch is unknown or ambiguous. Specify a branch code. Available codes: " + options));
		}
		return new Selection(matches.getFirst().getId(), matches.getFirst().getCode(), null);
	}

	private static boolean blank(String value) { return value == null || value.isBlank(); }
	private static Result clarify(String message) { return new Result("clarification_required", message, null); }
	private record Selection(UUID id, String scope, Result error) {}
	public record Result(String status, String message, Object data) {}
	public record StockRow(String branchCode, String branch, String productCode, String product,
		@JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal quantity, String baseUnit, boolean lowStock,
		boolean productActive, boolean branchActive) {}
	public record StockResult(LocalDate asOfDateUtc, String branchScope, List<StockRow> rows) {}
	public record ProfitResult(LocalDate startDate, LocalDate endDate, String branchScope, List<NetProfitReport.Total> totals) {}
}
