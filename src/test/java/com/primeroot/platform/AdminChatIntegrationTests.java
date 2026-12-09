package com.primeroot.platform;

import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import com.primeroot.platform.access.StaffService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"platform.bootstrap.enabled=false", "server.servlet.session.cookie.secure=false", "platform.inventory.currency=KES",
	"platform.chat.enabled=true", "spring.ai.openai.api-key=not-a-real-azure-key",
	"spring.ai.openai.chat.model=test-deployment",
	"spring.datasource.url=jdbc:h2:mem:admin-chat-integration-tests;MODE=PostgreSQL"})
class AdminChatIntegrationTests extends OidcTestSupport {
	private static final AdminChatTestProvider CHAT = chatProvider();
	@Autowired private JdbcTemplate jdbc;
	@Autowired private StaffService staff;
	private final LocalDate today = LocalDate.now(ZoneOffset.UTC);

	@DynamicPropertySource
	static void chatProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.ai.openai.base-url", CHAT::baseUrl);
	}

	@AfterAll
	static void closeChat() { CHAT.close(); }

	@BeforeEach
	void reset() {
		CHAT.reset();
		for (var table : List.of("audit_events", "expense_request_ids", "expenses", "spoilage_date_corrections", "stock_movements", "stock_batches",
				"stock_operations", "stock_thresholds", "product_packaging", "products", "product_classifications",
				"produce_types", "user_branches", "staff_users", "branches")) {
			jdbc.update("DELETE FROM " + table);
		}
		staff.bootstrap("admin", "Chat Administrator", OidcTestProvider.ADMIN_SUBJECT);
	}

	@Test
	void stockAndProfitRoundTripsUseLiveReportsWithoutMutatingBusinessData() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			fixture(admin);
			var batches = jdbc.queryForList("SELECT * FROM stock_batches");
			var movements = jdbc.queryForList("SELECT * FROM stock_movements ORDER BY id");
			var audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_events", Integer.class);
			var response = admin.mutate("POST", "/api/admin/chat", Map.of("message", "Current tomato stock?"));
			assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
			assertThat(admin.body(response).get("toolsUsed").toString()).isEqualTo("[\"getStockOnHand\"]");
			assertThat(response.body()).contains("Tomatoes", "8.000000", "KG");
			assertThat(CHAT.requests()).hasSize(2);
			var request = CHAT.requests().getFirst();
			assertThat(request.get("model").asText()).isEqualTo("test-deployment");
			assertThat(request.get("store").asBoolean()).isFalse();
			assertThat(request.get("max_completion_tokens").asInt()).isEqualTo(1200);
			assertThat(request.get("parallel_tool_calls").asBoolean()).isFalse();
			assertThat(request.has("temperature")).isFalse();
			assertThat(StreamSupport.stream(request.get("tools").spliterator(), false)
				.map(tool -> tool.get("function").get("name").asText()).toList())
				.containsExactlyInAnyOrder("getStockOnHand", "getProfitSummary", "getSalesSummary");
			var stock = lastToolResult();
			assertThat(stock.get("data").get("asOfDateUtc").asText()).isEqualTo(today.toString());
			assertThat(stock.get("data").get("rows").get(0).get("productCode").asText()).isEqualTo("TOMATO_KG");
			assertThat(stock.get("data").get("rows").get(0).get("branchCode").asText()).isEqualTo("MAIN");
			assertThat(stock.toString()).doesNotContain("purchaseUnitCost", "remainingCost", "staff", "customer");
			assertThat(admin.get("/ui/stock").body()).contains("id=\"admin-chat\"", "/assets/admin-chat.js");
			var profit = admin.mutate("POST", "/api/admin/chat", Map.of("message", "Profit this month?"));
			assertThat(profit.statusCode()).withFailMessage(profit.body()).isEqualTo(200);
			assertThat(profit.body()).contains("getProfitSummary", "-160.00");
			var result = lastToolResult().get("data");
			assertThat(result.get("startDate").asText()).isEqualTo(today.withDayOfMonth(1).toString());
			assertThat(result.get("endDate").asText()).isEqualTo(today.toString());
			var total = result.get("totals").get(0);
			assertThat(total.get("currency").asText()).isEqualTo("KES");
			assertThat(total.get("costOfGoodsSold").asText()).isEqualTo("0.00");
			assertThat(total.get("stockLosses").asText()).isEqualTo("160.00");
			assertThat(jdbc.queryForList("SELECT * FROM stock_batches")).isEqualTo(batches);
			assertThat(jdbc.queryForList("SELECT * FROM stock_movements ORDER BY id")).isEqualTo(movements);
			assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events", Integer.class)).isEqualTo(audits);
		}
	}

	@Test
	void stockFiltersUseProductCodesAndBranchesAndDoNotReturnUnfilteredResults() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			fixture(admin);
			CHAT.tool = "getStockOnHand";
			CHAT.arguments = "{\"productSearch\":\"tomato_kg\",\"branchCode\":\"main\"}";
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Tomato stock in MAIN")).statusCode()).isEqualTo(200);
			assertThat(lastToolResult().get("data").get("rows")).hasSize(1);
			assertThat(lastToolResult().get("data").get("branchScope").asText()).isEqualTo("MAIN");
			CHAT.arguments = "{\"productSearch\":\"potato\",\"branchCode\":\"MAIN\"}";
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Potato stock in MAIN")).statusCode()).isEqualTo(200);
			assertThat(lastToolResult().get("data").get("rows").isEmpty()).isTrue();
			CHAT.arguments = "{\"branchCode\":\"missing\"}";
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Stock at missing branch")).statusCode()).isEqualTo(200);
			assertThat(lastToolResult().get("status").asText()).isEqualTo("clarification_required");
			assertThat(lastToolResult().get("data").isNull()).isTrue();
		}
	}

	@Test
	void allIsABranchIdentifierAndOnlyOmittedOrBlankFiltersSelectEveryBranch() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			fixture(admin);
			var created = admin.mutate("POST", "/api/branches", Map.of(
				"code", "ALL", "name", "All branches", "active", true));
			assertThat(created.statusCode()).withFailMessage(created.body()).isEqualTo(201);
			var branch = admin.body(created).get("id").asText();
			var product = jdbc.queryForObject("SELECT id FROM products WHERE code = 'TOMATO_KG'", UUID.class);
			var unit = jdbc.queryForObject("SELECT id FROM units_of_measure WHERE code = 'KG'", UUID.class);
			var received = admin.mutate("POST", "/api/inventory/receipts", Map.of("requestId", UUID.randomUUID(),
				"branchId", branch, "receivedDate", today.toString(), "source", "Farm", "currency", "KES",
				"lines", List.of(Map.of("productId", product, "unitId", unit, "quantity", "3",
					"lotCode", "CHAT_ALL", "purchaseUnitCost", "40"))));
			assertThat(received.statusCode()).withFailMessage(received.body()).isEqualTo(201);
			var batch = admin.body(received).get("movements").get(0).get("batchId").asText();
			assertThat(admin.mutate("POST", "/api/inventory/spoilage", Map.of("requestId", UUID.randomUUID(),
				"branchId", branch, "batchId", batch, "quantity", "1", "reason", "Damaged")).statusCode()).isEqualTo(200);
			for (var filter : List.of("ALL", "all", "All branches")) {
				CHAT.arguments = "{\"branchCode\":\"" + filter + "\"}";
				CHAT.tool = "getStockOnHand";
				assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Stock at branch " + filter))
					.statusCode()).isEqualTo(200);
				var stock = lastToolResult().get("data");
				assertThat(stock.get("branchScope").asText()).isEqualTo("ALL");
				assertThat(stock.get("rows")).hasSize(1);
				assertThat(stock.get("rows").get(0).get("branchCode").asText()).isEqualTo("ALL");
				assertThat(stock.get("rows").get(0).get("quantity").asText()).isEqualTo("2.000000");
				CHAT.tool = "getProfitSummary";
				assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Profit at branch " + filter))
					.statusCode()).isEqualTo(200);
				var profit = lastToolResult().get("data");
				assertThat(profit.get("branchScope").asText()).isEqualTo("ALL");
				assertThat(profit.get("totals").get(0).get("netProfit").asText()).isEqualTo("-40.00");
			}
			CHAT.tool = "getStockOnHand";
			CHAT.arguments = "{}";
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Stock across every branch"))
				.statusCode()).isEqualTo(200);
			assertThat(lastToolResult().get("data").get("rows")).hasSize(2);
			CHAT.tool = "getProfitSummary";
			CHAT.arguments = "{\"branchCode\":\"  \"}";
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Profit across every branch"))
				.statusCode()).isEqualTo(200);
			assertThat(lastToolResult().get("data").get("branchScope").asText()).isEqualTo("All permitted branches");
			assertThat(lastToolResult().get("data").get("totals").get(0).get("netProfit").asText()).isEqualTo("-200.00");
		}
	}

	@Test
	void profitKeepsCurrenciesSeparateAndUnknownCostProfitUnavailable() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			fixture(admin);
			var branch = jdbc.queryForObject("SELECT id FROM branches WHERE code = 'MAIN'", UUID.class);
			var expense = admin.mutate("POST", "/api/expenses", Map.of("requestId", UUID.randomUUID(),
				"branchId", branch, "paidDate", today.toString(), "category", "TRANSPORT",
				"description", "Delivery", "amount", "9", "paymentMethod", "CASH"));
			assertThat(expense.statusCode()).withFailMessage(expense.body()).isEqualTo(201);
			jdbc.update("UPDATE expenses SET currency = 'USD'");
			CHAT.tool = "getProfitSummary";
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Profit summary")).statusCode()).isEqualTo(200);
			var totals = lastToolResult().get("data").get("totals");
			assertThat(totals.size()).isEqualTo(2);
			assertThat(totals.get(0).get("currency").asText()).isEqualTo("KES");
			assertThat(totals.get(0).get("netProfit").asText()).isEqualTo("-160.00");
			assertThat(totals.get(1).get("currency").asText()).isEqualTo("USD");
			assertThat(totals.get(1).get("netProfit").asText()).isEqualTo("-9.00");
			jdbc.update("UPDATE stock_batches SET currency = NULL, purchase_unit_cost = NULL, received_cost = NULL, remaining_cost = NULL");
			jdbc.update("UPDATE stock_movements SET cost_change = NULL");
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Refresh profit summary")).statusCode()).isEqualTo(200);
			totals = lastToolResult().get("data").get("totals");
			assertThat(totals.size()).isEqualTo(2);
			for (var total : totals) assertThat(total.get("netProfit").isNull()).isTrue();
			var unknown = StreamSupport.stream(totals.spliterator(), false)
				.filter(total -> total.get("currency").asText().equals("UNKNOWN")).findFirst().orElseThrow();
			assertThat(unknown.get("unknownCosts").asInt()).isEqualTo(1);
		}
	}

	@Test
	void authorizationCsrfAndInputValidationRunBeforeCallingTheProvider() throws Exception {
		try (var anonymous = browser(); var admin = browser(); var restricted = browser()) {
			assertThat(anonymous.mutate("POST", "/api/admin/chat", Map.of("message", "Stock?")).statusCode()).isEqualTo(401);
			admin.adminLogin();
			assertThat(admin.send("POST", URI.create("http://localhost:" + port + "/api/admin/chat"),
				Map.of("message", "Stock?"), null).statusCode()).isEqualTo(403);
			for (var question : List.of("", " ", "x".repeat(1001))) {
				assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", question)).statusCode()).isEqualTo(400);
			}
			assertThat(admin.mutate("POST", "/api/users", Map.of("username", "reporter", "fullName", "Reporter",
				"subject", "reporter", "allBranches", true, "branchIds", List.of())).statusCode()).isEqualTo(201);
			restricted.login("reporter", List.of("STOCK_VIEW", "PROFIT_VIEW"), OidcTestProvider.Fault.NONE);
			assertThat(restricted.mutate("POST", "/api/admin/chat", Map.of("message", "Stock?")).statusCode()).isEqualTo(403);
			assertThat(restricted.mutate("DELETE", "/api/admin/chat", null).statusCode()).isEqualTo(403);
			assertThat(restricted.get("/home").body()).doesNotContain("id=\"admin-chat\"", "/assets/admin-chat.js");
			var branch = admin.body(admin.mutate("POST", "/api/branches", Map.of(
				"code", "SCOPED", "name", "Scoped", "active", true))).get("id").asText();
			assertThat(admin.mutate("POST", "/api/users", Map.of("username", "scoped", "fullName", "Scoped",
				"subject", "scoped", "allBranches", false, "branchIds", List.of(branch))).statusCode()).isEqualTo(201);
			restricted.login("scoped", ALL_PERMISSIONS, OidcTestProvider.Fault.NONE);
			assertThat(restricted.mutate("POST", "/api/admin/chat", Map.of("message", "Profit?")).statusCode()).isEqualTo(403);
			assertThat(restricted.get("/ui/sales").body()).doesNotContain("id=\"admin-chat\"");
			assertThat(CHAT.requests()).isEmpty();
		}
	}

	@Test
	void providerErrorsUnsupportedToolsAndUnboundedLoopsFailSafely() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			for (var mode : List.of(AdminChatTestProvider.Mode.FAILURE, AdminChatTestProvider.Mode.UNKNOWN_TOOL,
					AdminChatTestProvider.Mode.LOOP)) {
				CHAT.reset();
				CHAT.mode = mode;
				var result = admin.mutate("POST", "/api/admin/chat", Map.of("message", "Stock?"));
				assertThat(result.statusCode()).as(mode.name()).withFailMessage(result.body()).isEqualTo(502);
				assertThat(result.body()).doesNotContain("provider-private-error-detail", "not-a-real-azure-key");
				assertThat(CHAT.requests().size()).isLessThanOrEqualTo(3);
			}
			CHAT.reset();
			CHAT.arguments = "{not valid json";
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Stock?")).statusCode()).isEqualTo(502);
			CHAT.reset();
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Stock?")).statusCode()).isEqualTo(200);
		}
	}

	@Test
	void sharedSalesToolUsesTypedDatesAndKeepsInvalidFiltersInsteadOfDroppingThem() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			CHAT.tool = "getSalesSummary";
			var response = admin.mutate("POST", "/api/admin/chat", Map.of("message", "What did we sell yesterday?"));
			assertThat(response.statusCode()).isEqualTo(200);
			assertThat(admin.body(response).get("toolsUsed").toString()).isEqualTo("[\"getSalesSummary\"]");
			var data = lastToolResult().get("data");
			assertThat(data.get("startDate").asText()).isEqualTo(today.minusDays(1).toString());
			assertThat(data.get("endDate").asText()).isEqualTo(today.minusDays(1).toString());
			assertThat(data.get("totals").isEmpty()).isTrue();
			for (var arguments : List.of("{\"startDate\":\"invalid\",\"endDate\":\"2025-01-01\"}",
					"{\"startDate\":\"2025-01-01\"}", "{\"branchCode\":\"not-a-branch\"}")) {
				CHAT.arguments = arguments;
				assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Sales summary")).statusCode()).isEqualTo(200);
				assertThat(lastToolResult().get("status").asText()).isEqualTo("clarification_required");
				assertThat(lastToolResult().get("data").isNull()).isTrue();
			}
		}
	}

	@Test
	void invalidDatesAndUnknownBranchesAskForClarificationRatherThanDroppingFilters() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			CHAT.tool = "getProfitSummary";
			for (var arguments : List.of("{\"startDate\":\"invalid\",\"endDate\":\"2025-01-01\"}",
					"{\"startDate\":\"2025-01-01\"}",
					"{\"startDate\":\"" + today + "\",\"endDate\":\"" + today.plusDays(1) + "\"}",
					"{\"branchCode\":\"not-a-branch\"}")) {
				CHAT.arguments = arguments;
				var result = admin.mutate("POST", "/api/admin/chat", Map.of("message", "Profit?"));
				assertThat(result.statusCode()).withFailMessage(result.body()).isEqualTo(200);
				assertThat(lastToolResult().get("status").asText()).isEqualTo("clarification_required");
				assertThat(lastToolResult().get("data").isNull()).isTrue();
			}
		}
	}

	@Test
	void historyIsServerOwnedSessionIsolatedBoundedAndClearable() throws Exception {
		try (var first = browser(); var other = browser()) {
			first.adminLogin();
			other.adminLogin();
			CHAT.mode = AdminChatTestProvider.Mode.NO_TOOLS;
			for (int index = 0; index < 5; index++) {
				var response = first.mutate("POST", "/api/admin/chat", Map.of("message", "Question-" + index));
				assertThat(response.statusCode()).isEqualTo(200);
				assertThat(response.body()).doesNotContain("999999");
				assertThat(response.body()).contains("current stock on hand");
				assertThat(response.body()).contains("\"toolsUsed\":[]");
			}
			var history = CHAT.requests().getLast().get("messages");
			assertThat(history.size()).isEqualTo(8);
			assertThat(history.toString()).doesNotContain("Question-0").contains("Question-1", "Question-4");
			assertThat(other.mutate("POST", "/api/admin/chat", Map.of("message", "Different session")).statusCode()).isEqualTo(200);
			assertThat(CHAT.requests().getLast().get("messages").size()).isEqualTo(2);
			assertThat(first.mutate("DELETE", "/api/admin/chat", null).statusCode()).isEqualTo(200);
			assertThat(first.mutate("POST", "/api/admin/chat", Map.of("message", "Fresh session history")).statusCode()).isEqualTo(200);
			assertThat(CHAT.requests().getLast().get("messages").size()).isEqualTo(2);
		}
	}

	@Test
	void sessionRateLimitSurvivesHistoryReset() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			CHAT.mode = AdminChatTestProvider.Mode.NO_TOOLS;
			for (int index = 0; index < 20; index++) {
				assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Help")).statusCode()).isEqualTo(200);
			}
			assertThat(admin.mutate("DELETE", "/api/admin/chat", null).statusCode()).isEqualTo(200);
			assertThat(admin.mutate("POST", "/api/admin/chat", Map.of("message", "Help")).statusCode()).isEqualTo(429);
			assertThat(CHAT.requests()).hasSize(20);
		}
	}

	private JsonNode lastToolResult() {
		var messages = CHAT.requests().getLast().get("messages");
		return json.readTree(messages.get(messages.size() - 1).get("content").asText());
	}

	private void fixture(Browser admin) throws Exception {
		var branch = admin.body(admin.mutate("POST", "/api/branches", Map.of(
			"code", "MAIN", "name", "Main", "active", true))).get("id").asText();
		var type = admin.body(admin.mutate("POST", "/api/catalogue/types", Map.of(
			"code", "TOMATO", "name", "Tomatoes", "active", true))).get("id").asText();
		var unit = jdbc.queryForObject("SELECT id FROM units_of_measure WHERE code = 'KG'", UUID.class);
		var product = admin.body(admin.mutate("POST", "/api/catalogue/products", Map.of(
			"code", "TOMATO_KG", "name", "Tomatoes", "active", true, "produceTypeId", type, "baseUnitId", unit))).get("id").asText();
		var received = admin.mutate("POST", "/api/inventory/receipts", Map.of("requestId", UUID.randomUUID(),
			"branchId", branch, "receivedDate", today.toString(), "source", "Farm", "currency", "KES",
			"lines", List.of(Map.of("productId", product, "unitId", unit, "quantity", "10",
				"lotCode", "CHAT", "purchaseUnitCost", "80"))));
		assertThat(received.statusCode()).withFailMessage(received.body()).isEqualTo(201);
		var batch = admin.body(received).get("movements").get(0).get("batchId").asText();
		assertThat(admin.mutate("POST", "/api/inventory/spoilage", Map.of("requestId", UUID.randomUUID(),
			"branchId", branch, "batchId", batch, "quantity", "2", "reason", "Damaged")).statusCode()).isEqualTo(200);
	}

	private static AdminChatTestProvider chatProvider() {
		try { return new AdminChatTestProvider(); }
		catch (java.io.IOException exception) { throw new ExceptionInInitializerError(exception); }
	}
}
