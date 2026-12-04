package com.primeroot.platform;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.primeroot.platform.access.StaffService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
	"platform.bootstrap.enabled=false", "server.servlet.session.cookie.secure=false", "platform.inventory.currency=KES",
	"spring.datasource.url=jdbc:h2:mem:inventory-integration-tests;MODE=PostgreSQL"})
class InventoryIntegrationTests extends OidcTestSupport {
	@Autowired private JdbcTemplate jdbc;
	@Autowired private StaffService staff;
	private final LocalDate today = LocalDate.now(ZoneOffset.UTC);

	@BeforeEach
	void reset() {
		for (var table : List.of("audit_events", "spoilage_date_corrections", "stock_movements", "stock_batches", "stock_operations",
				"stock_thresholds", "product_packaging", "products", "product_classifications", "produce_types",
				"user_branches", "staff_users", "branches")) {
			jdbc.update("DELETE FROM " + table);
		}
		staff.bootstrap("admin", "Inventory Administrator", OidcTestProvider.ADMIN_SUBJECT);
	}

	@Test
	void spoilageDateAndAuditedCorrectionsMoveLossesBetweenPeriodsWithoutChangingStockOrPosting() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var oldDate = today.withDayOfMonth(1).minusDays(1);
			var receipt = new java.util.HashMap<>(receipt(branch, List.of(line(product, "KG", "10", "DATED"))));
			receipt.put("receivedDate", oldDate.minusDays(1).toString());
			var received = admin.body(admin.mutate("POST", "/api/inventory/receipts", receipt));
			var batch = received.get("movements").get(0).get("batchId").asText();
			var request = new java.util.HashMap<>(change(branch, batch, "2", "Rotten"));
			request.put("spoilageDate", oldDate.toString());
			var response = admin.mutate("POST", "/api/inventory/spoilage", request);
			assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
			assertThat(admin.mutate("POST", "/api/inventory/spoilage", request).statusCode()).isEqualTo(200);
			var posted = admin.body(response).get("movements").get(0);
			var movement = posted.get("id").asText();
			var operation = UUID.fromString(posted.get("operationId").asText());
			assertThat(posted.get("spoilageDate").asText()).isEqualTo(oldDate.toString());
			assertThat(posted.get("postedAt").asText()).startsWith(today.toString());
			assertThat(admin.get("/ui/stock?start=" + oldDate + "&end=" + oldDate).body())
				.contains("Spoilage: " + oldDate, "Edit date", "Date history", "name=\"spoilageDate\"");
			assertThat(admin.body(admin.get("/api/inventory?start=" + oldDate + "&end=" + oldDate))
				.get("movements").size()).isEqualTo(1);
			assertThat(admin.body(admin.get("/api/inventory?start=" + oldDate + "&end=" + oldDate))
				.get("balances").get(0).get("spoilage").asText()).isEqualTo("2.000000");
			var lossUrl = "/api/finance/reports/net-profit?start=" + oldDate + "&end=" + oldDate;
			var priorTotal = admin.body(admin.get(lossUrl)).get("totals").get(0);
			assertThat(priorTotal.get("stockLosses").asText()).isEqualTo("160.00");
			assertThat(priorTotal.get("netProfit").asText()).isEqualTo("-160.00");
			assertThat(admin.get("/home?month=" + oldDate.toString().substring(0, 7)).body())
				.contains("data-spoilage-count=\"1\"", "data-amount=\"160.00\"");
			assertThat(admin.get("/home").body()).contains("data-spoilage-count=\"0\"");
			assertThat(admin.get("/ui/reports/stock-losses?start=" + oldDate + "&end=" + oldDate).body())
				.contains("160.00", "Tomatoes");
			var stockBefore = jdbc.queryForMap("SELECT quantity, remaining_cost FROM stock_batches WHERE id = ?", UUID.fromString(batch));
			var ledgerBefore = jdbc.queryForMap("SELECT quantity, cost_change FROM stock_movements WHERE id = ?", UUID.fromString(movement));
			var postingBefore = jdbc.queryForMap("SELECT posted_at, actor_id, notes, request_hash FROM stock_operations WHERE id = ?", operation);
			var correction = Map.of("requestId", UUID.randomUUID(), "branchId", branch, "movementId", movement,
				"spoilageDate", today.toString(), "expectedVersion", 0, "reason", "Correct loss day");
			var corrected = admin.mutate("POST", "/api/inventory/spoilage-dates", correction);
			assertThat(corrected.statusCode()).withFailMessage(corrected.body()).isEqualTo(200);
			assertThat(admin.body(corrected).get("movements").get(0).get("version").asLong()).isEqualTo(1);
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", correction).statusCode()).isEqualTo(200);
			assertThat(admin.body(admin.get(lossUrl)).get("totals").isEmpty()).isTrue();
			var current = admin.body(admin.get("/api/finance/reports/net-profit?start=" + today + "&end=" + today)).get("totals").get(0);
			assertThat(current.get("netProfit").asText()).isEqualTo("-160.00");
			assertThat(admin.get("/home").body()).contains("data-spoilage-count=\"1\"");
			assertThat(admin.get("/home?month=" + oldDate.toString().substring(0, 7)).body()).contains("data-spoilage-count=\"0\"");
			assertThat(jdbc.queryForMap("SELECT quantity, remaining_cost FROM stock_batches WHERE id = ?", UUID.fromString(batch))).isEqualTo(stockBefore);
			assertThat(jdbc.queryForMap("SELECT quantity, cost_change FROM stock_movements WHERE id = ?", UUID.fromString(movement))).isEqualTo(ledgerBefore);
			assertThat(jdbc.queryForMap("SELECT posted_at, actor_id, notes, request_hash FROM stock_operations WHERE id = ?", operation)).isEqualTo(postingBefore);
			assertThat(count("stock_movements")).isEqualTo(2);
			assertThat(count("spoilage_date_corrections")).isEqualTo(1);
			assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'SPOILAGE_DATE_CORRECTED'", Integer.class)).isEqualTo(1);
			var history = admin.body(admin.get("/api/inventory/spoilage-dates?movementId=" + movement));
			assertThat(history.size()).isEqualTo(1);
			assertThat(history.get(0).get("previousDate").asText()).isEqualTo(oldDate.toString());
			assertThat(history.get(0).get("correctedDate").asText()).isEqualTo(today.toString());
			assertThat(history.get(0).get("reason").asText()).isEqualTo("Correct loss day");
			assertThat(admin.mutate("POST", "/api/inventory/reversals", reverse(branch, movement, "Undo")).statusCode()).isEqualTo(200);
			assertThat(admin.body(admin.get("/api/finance/reports/net-profit?start=" + today + "&end=" + today))
				.get("totals").get(0).get("netProfit").asText()).isEqualTo("0.00");
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void spoilageDateValidationPermissionsAndStaleOrReversedCorrectionsAreEnforced() throws Exception {
		try (var admin = browser(); var scoped = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var other = branch(admin, "OTHER");
			var product = product(admin);
			var receipt = new java.util.HashMap<>(receipt(branch, List.of(line(product, "KG", "10", "DATES"))));
			receipt.put("receivedDate", today.minusDays(2).toString());
			var received = admin.body(admin.mutate("POST", "/api/inventory/receipts", receipt));
			var batch = received.get("movements").get(0).get("batchId").asText();
			for (var date : List.of(today.plusDays(1).toString(), today.minusDays(3).toString(), "1969-12-31", "not-a-date")) {
				var invalid = new java.util.HashMap<>(change(branch, batch, "1", "Loss"));
				invalid.put("spoilageDate", date);
				assertThat(admin.mutate("POST", "/api/inventory/spoilage", invalid).statusCode()).isEqualTo(400);
			}
			var legacyRequest = change(branch, batch, "1", "Legacy client");
			var posted = admin.body(admin.mutate("POST", "/api/inventory/spoilage", legacyRequest)).get("movements").get(0);
			assertThat(posted.get("spoilageDate").asText()).isEqualTo(today.toString());
			var actor = jdbc.queryForObject("SELECT actor_id FROM stock_operations WHERE id = ?", UUID.class, UUID.fromString(posted.get("operationId").asText()));
			record LegacyChange(UUID requestId, UUID branchId, UUID batchId, BigDecimal quantity, String reason) {}
			var legacy = json.readValue(json.writeValueAsString(legacyRequest), LegacyChange.class);
			assertThat(jdbc.queryForObject("SELECT request_hash FROM stock_operations WHERE id = ?", String.class, legacy.requestId()))
				.isEqualTo(com.primeroot.platform.inventory.PostingFingerprint.of(json, com.primeroot.platform.inventory.StockOperation.Kind.SPOILAGE, actor, legacy));
			var movement = posted.get("id").asText();
			var correction = new java.util.HashMap<String, Object>(Map.of("requestId", UUID.randomUUID(), "branchId", branch,
				"movementId", movement, "spoilageDate", today.minusDays(1).toString(), "expectedVersion", 0, "reason", "Correct day"));
			for (var date : List.of(today.plusDays(1), today.minusDays(3), LocalDate.of(1969, 12, 31), today)) {
				var invalid = new java.util.HashMap<>(correction);
				invalid.put("spoilageDate", date.toString());
				assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", invalid).statusCode()).isEqualTo(400);
			}
			var invalid = new java.util.HashMap<>(correction);
			invalid.put("reason", " ");
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", invalid).statusCode()).isEqualTo(400);
			invalid = new java.util.HashMap<>(correction);
			invalid.put("movementId", received.get("movements").get(0).get("id").asText());
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", invalid).statusCode()).isEqualTo(409);
			invalid = new java.util.HashMap<>(correction);
			invalid.put("branchId", other);
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", invalid).statusCode()).isEqualTo(404);
			assertThat(admin.mutate("POST", "/api/users", Map.of("username", "spoilage.editor", "fullName", "Spoilage Editor",
				"subject", "spoilage-editor", "allBranches", false, "branchIds", List.of(other))).statusCode()).isEqualTo(201);
			scoped.login("spoilage-editor", List.of("STOCK_VIEW", "STOCK_SPOILAGE"), OidcTestProvider.Fault.NONE);
			assertThat(scoped.mutate("POST", "/api/inventory/spoilage-dates", correction).statusCode()).isEqualTo(403);
			assertThat(scoped.get("/api/inventory/spoilage-dates?movementId=" + movement).statusCode()).isEqualTo(403);
			scoped.login("spoilage-editor", List.of("STOCK_VIEW"), OidcTestProvider.Fault.NONE);
			assertThat(scoped.mutate("POST", "/api/inventory/spoilage-dates", correction).statusCode()).isEqualTo(403);
			assertThat(scoped.get("/ui/stock").body()).doesNotContain("data-spoilage-date", "data-stock=\"spoilage-dates\"");
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", correction).statusCode()).isEqualTo(200);
			invalid = new java.util.HashMap<>(correction);
			invalid.put("reason", "Changed retry");
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", invalid).statusCode()).isEqualTo(409);
			invalid = new java.util.HashMap<>(correction);
			invalid.put("requestId", UUID.randomUUID());
			invalid.put("spoilageDate", today.toString());
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", invalid).statusCode()).isEqualTo(412);
			var reversal = admin.mutate("POST", "/api/inventory/reversals", reverse(branch, movement, "Undo"));
			assertThat(reversal.statusCode()).isEqualTo(200);
			assertThat(admin.body(admin.get("/api/finance/reports/net-profit?start=" + today.minusDays(1) + "&end=" + today.minusDays(1)))
				.get("totals").get(0).get("stockLosses").asText()).isEqualTo("80.00");
			assertThat(admin.body(admin.get("/api/finance/reports/net-profit?start=" + today + "&end=" + today))
				.get("totals").get(0).get("stockLosses").asText()).isEqualTo("-80.00");
			invalid.put("expectedVersion", 1);
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", invalid).statusCode()).isEqualTo(409);
			invalid.put("movementId", admin.body(reversal).get("movements").get(0).get("id").asText());
			assertThat(admin.mutate("POST", "/api/inventory/spoilage-dates", invalid).statusCode()).isEqualTo(409);
			assertThat(count("spoilage_date_corrections")).isEqualTo(1);
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void competingSpoilageDateCorrectionsCannotOverwriteEachOther() throws Exception {
		try (var admin = browser(); var peer = browser()) {
			admin.adminLogin();
			peer.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var receipt = new java.util.HashMap<>(receipt(branch, List.of(line(product, "KG", "10", "CONCURRENT"))));
			receipt.put("receivedDate", today.minusDays(3).toString());
			var received = admin.body(admin.mutate("POST", "/api/inventory/receipts", receipt));
			var posted = admin.body(admin.mutate("POST", "/api/inventory/spoilage",
				change(branch, received.get("movements").get(0).get("batchId").asText(), "1", "Loss"))).get("movements").get(0);
			var first = Map.of("requestId", UUID.randomUUID(), "branchId", branch, "movementId", posted.get("id").asText(),
				"spoilageDate", today.minusDays(1).toString(), "expectedVersion", 0, "reason", "First editor");
			var second = new java.util.HashMap<>(first);
			second.put("requestId", UUID.randomUUID());
			second.put("spoilageDate", today.minusDays(2).toString());
			try (var pool = Executors.newFixedThreadPool(2)) {
				var start = new CountDownLatch(1);
				var one = pool.submit(() -> { start.await(); return admin.mutate("POST", "/api/inventory/spoilage-dates", first).statusCode(); });
				var two = pool.submit(() -> { start.await(); return peer.mutate("POST", "/api/inventory/spoilage-dates", second).statusCode(); });
				start.countDown();
				assertThat(List.of(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS)))
					.contains(200).containsAnyOf(409, 412);
			}
			assertThat(count("spoilage_date_corrections")).isEqualTo(1);
			assertThat(count("stock_movements")).isEqualTo(2);
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void receiptReferencesAreScopedReservedConcurrentlyAndStableOnRetries() throws Exception {
		try (var admin = browser(); var second = browser(); var viewer = browser(); var anonymous = browser()) {
			admin.adminLogin();
			second.adminLogin();
			var branch = branch(admin, "MAIN");
			var other = branch(admin, "OTHER");
			var path = "/api/inventory/receipt-references";
			var date = today.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
			var request = Map.of("requestId", UUID.randomUUID(), "branchId", branch, "receivedDate", today.toString());
			var response = admin.mutate("POST", path, request);
			assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
			assertThat(admin.body(response).get("reference").asText()).isEqualTo("DEL-MAIN-" + date + "-001");
			assertThat(admin.body(admin.mutate("POST", path, request)).get("reference").asText())
				.isEqualTo("DEL-MAIN-" + date + "-001");
			assertThat(admin.mutate("POST", path, Map.of("requestId", request.get("requestId"),
				"branchId", branch, "receivedDate", today.minusDays(1).toString())).statusCode()).isEqualTo(409);
			try (var pool = Executors.newFixedThreadPool(2)) {
				var start = new CountDownLatch(1);
				var one = pool.submit(() -> { start.await(); return admin.body(admin.mutate("POST", path,
					Map.of("requestId", UUID.randomUUID(), "branchId", branch, "receivedDate", today.toString())))
					.get("reference").asText(); });
				var two = pool.submit(() -> { start.await(); return second.body(second.mutate("POST", path,
					Map.of("requestId", UUID.randomUUID(), "branchId", branch, "receivedDate", today.toString())))
					.get("reference").asText(); });
				start.countDown();
				assertThat(Set.of(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS)))
					.containsExactlyInAnyOrder("DEL-MAIN-" + date + "-002", "DEL-MAIN-" + date + "-003");
			}
			assertThat(admin.body(admin.mutate("POST", path, Map.of("requestId", UUID.randomUUID(),
				"branchId", other, "receivedDate", today.toString()))).get("reference").asText())
				.isEqualTo("DEL-OTHER-" + date + "-001");
			assertThat(admin.body(admin.mutate("POST", path, Map.of("requestId", UUID.randomUUID(),
				"branchId", branch, "receivedDate", today.minusDays(1).toString()))).get("reference").asText())
				.endsWith("-001");
			assertThat(admin.mutate("POST", path, Map.of("requestId", UUID.randomUUID(),
				"branchId", branch, "receivedDate", today.plusDays(1).toString())).statusCode()).isEqualTo(400);
			assertThat(admin.mutate("POST", path, Map.of("requestId", UUID.randomUUID(),
				"branchId", branch, "receivedDate", "1969-12-31")).statusCode()).isEqualTo(400);
			viewer.login("reference-user", List.of("STOCK_RECEIVE"), OidcTestProvider.Fault.NONE);
			assertThat(admin.mutate("POST", "/api/users", Map.of("username", "reference.user", "fullName", "Receiver",
				"subject", "reference-user", "allBranches", false, "branchIds", List.of(branch))).statusCode()).isEqualTo(201);
			viewer.login("reference-user", List.of("STOCK_RECEIVE"), OidcTestProvider.Fault.NONE);
			assertThat(viewer.mutate("POST", path, request).statusCode()).isEqualTo(409);
			assertThat(viewer.mutate("POST", path, Map.of("requestId", UUID.randomUUID(),
				"branchId", other, "receivedDate", today.toString())).statusCode()).isEqualTo(403);
			viewer.login("reference-user", List.of("STOCK_VIEW"), OidcTestProvider.Fault.NONE);
			assertThat(viewer.mutate("POST", path, request).statusCode()).isEqualTo(403);
			assertThat(anonymous.mutate("POST", path, request).statusCode()).isIn(401, 403);
			jdbc.update("UPDATE branches SET active = false WHERE id = ?", UUID.fromString(other));
			assertThat(admin.mutate("POST", path, Map.of("requestId", UUID.randomUUID(),
				"branchId", other, "receivedDate", today.toString())).statusCode()).isEqualTo(400);
			assertThat(count("stock_operations")).isZero();
		}
	}

	@Test
	void generatedReferencesSkipExistingDeliveryNamesAndRemainEditableOnPosting() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var date = today.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
			var existing = new java.util.HashMap<>(receipt(branch, List.of(line(product, "KG", "1", "OLD-LOT"))));
			existing.put("source", "DEL-MAIN-" + date + "-001");
			assertThat(admin.mutate("POST", "/api/inventory/receipts", existing).statusCode()).isEqualTo(201);
			var generated = admin.body(admin.mutate("POST", "/api/inventory/receipt-references",
				Map.of("requestId", UUID.randomUUID(), "branchId", branch, "receivedDate", today.toString())))
				.get("reference").asText();
			assertThat(generated).isEqualTo("DEL-MAIN-" + date + "-002");
			var automatic = new java.util.HashMap<>(receipt(branch, List.of(line(product, "KG", "1", generated + "-01"))));
			automatic.put("source", generated);
			assertThat(admin.mutate("POST", "/api/inventory/receipts", automatic).statusCode()).isEqualTo(201);
			assertThat(admin.mutate("POST", "/api/inventory/receipts", automatic).statusCode()).isEqualTo(201);
			assertThat(admin.body(admin.get("/api/inventory/batches?search=" + generated)).get("batches").get(0)
				.get("lotCode").asText()).isEqualTo(generated + "-01");
			var overridden = new java.util.HashMap<>(receipt(branch, List.of(line(product, "KG", "2", "SUPPLIER-LOT"))));
			overridden.put("source", "Supplier invoice 123");
			assertThat(admin.mutate("POST", "/api/inventory/receipts", overridden).statusCode()).isEqualTo(201);
			assertThat(admin.mutate("POST", "/api/inventory/receipts", overridden).statusCode()).isEqualTo(201);
			assertThat(count("stock_operations")).isEqualTo(3);
			assertThat(admin.body(admin.get("/api/inventory/batches?search=SUPPLIER-LOT")).get("batches").size()).isEqualTo(1);
		}
	}

	@Test
	void oneDeliveryCanReceiveDistinctGradesOfTheSameProductAndLotWithoutChangingHistoricGrades() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var type = jdbc.queryForObject("SELECT produce_type_id FROM products WHERE id = ?", UUID.class, UUID.fromString(product)).toString();
			var small = grade(admin, type, "SMALL", "Small", "GRADE", true);
			var medium = grade(admin, type, "MEDIUM", "Medium", "GRADE", true);
			var large = grade(admin, type, "LARGE", "Large", "GRADE", true);
			var first = new java.util.HashMap<>(line(product, "KG", "10", "DELIVERY-1"));
			first.put("gradeId", small);
			var second = new java.util.HashMap<>(line(product, "KG", "20", "DELIVERY-1"));
			second.put("gradeId", medium);
			var third = new java.util.HashMap<>(line(product, "KG", "30", "DELIVERY-1"));
			third.put("gradeId", large);
			var request = receipt(branch, List.of(first, second, third));
			var response = admin.mutate("POST", "/api/inventory/receipts", request);
			assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(201);
			var posted = admin.body(response);
			assertThat(posted.get("movements").size()).isEqualTo(3);
			var ids = new java.util.HashSet<String>();
			for (var movement : posted.get("movements")) ids.add(movement.get("batchId").asText());
			assertThat(ids).hasSize(3);
			assertThat(posted.toString()).contains("\"grade\":\"Small\"", "\"grade\":\"Medium\"", "\"grade\":\"Large\"");
			assertThat(count("stock_operations")).isEqualTo(1);
			assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(201);
			first.put("gradeId", large);
			assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(409);
			var batches = admin.body(admin.get("/api/inventory/batches?search=small")).get("batches");
			assertThat(batches.size()).isEqualTo(1);
			var batch = batches.get(0);
			assertThat(batch.get("grade").asText()).isEqualTo("Small");
			assertThat(batch.get("gradeId").asText()).isEqualTo(small);
			assertThat(batch.get("lotCode").asText()).isEqualTo("DELIVERY-1");
			assertThat(batch.get("quantity").asText()).isEqualTo("10.000000");
			assertThat(admin.body(admin.get("/api/inventory")).get("balances").get(0).get("current").asText()).isEqualTo("60.000000");
			assertThat(admin.mutateWithIfMatch("PUT", "/api/catalogue/classifications/" + small, Map.of("code", "SMALL",
				"name", "Renamed small", "active", false, "produceTypeId", type, "kind", "GRADE"), "\"0\"").statusCode()).isEqualTo(200);
			assertThat(admin.body(admin.get("/api/inventory/batches?search=small")).get("batches").get(0).get("grade").asText()).isEqualTo("Small");
			assertThat(admin.mutateWithIfMatch("PUT", "/api/catalogue/classifications/" + small, Map.of("code", "SMALL",
				"name", "Renamed small", "active", false, "produceTypeId", type, "kind", "VARIETY"), "\"1\"").statusCode()).isEqualTo(409);
			var ui = admin.get("/ui/stock?batchSearch=Small").body();
			assertThat(ui).contains(" / Small / DELIVERY-1", "Small");
			assertThat(admin.mutate("POST", "/api/inventory/spoilage",
				change(branch, batch.get("id").asText(), "1", "Small-grade damage")).statusCode()).isEqualTo(200);
			assertThat(admin.body(admin.get("/api/inventory/batches?search=medium")).get("batches").get(0).get("quantity").asText()).isEqualTo("20.000000");
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void invalidReceivingGradesRollBackTheWholeDeliveryAndOmittingGradeRetainsLegacyRetryHashes() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var type = jdbc.queryForObject("SELECT produce_type_id FROM products WHERE id = ?", UUID.class, UUID.fromString(product)).toString();
			var otherType = admin.body(admin.mutate("POST", "/api/catalogue/types", Map.of("code", "OTHER", "name", "Other", "active", true))).get("id").asText();
			var wrongType = grade(admin, otherType, "OTHER_SMALL", "Other small", "GRADE", true);
			var variety = grade(admin, type, "VARIETY", "Variety", "VARIETY", true);
			var inactive = grade(admin, type, "INACTIVE", "Inactive grade", "GRADE", false);
			for (var grade : List.of(wrongType, variety, inactive, UUID.randomUUID().toString())) {
				var invalid = new java.util.HashMap<>(line(product, "KG", "1", "BAD"));
				invalid.put("gradeId", grade);
				assertThat(admin.mutate("POST", "/api/inventory/receipts",
					receipt(branch, List.of(line(product, "KG", "1", "GOOD"), invalid))).statusCode())
					.isEqualTo(grade.equals(wrongType) || grade.equals(variety) || grade.equals(inactive) ? 400 : 404);
				assertThat(count("stock_operations")).isZero();
				assertThat(count("stock_batches")).isZero();
				assertThat(count("stock_movements")).isZero();
			}
			var request = receipt(branch, List.of(line(product, "KG", "1", "UNGRADED")));
			var posted = admin.body(admin.mutate("POST", "/api/inventory/receipts", request));
			record LegacyLine(UUID productId, UUID unitId, BigDecimal quantity, BigDecimal purchaseUnitCost,
				BigDecimal measuredBaseQuantity, String lotCode, LocalDate expiryDate) {}
			record LegacyReceipt(UUID requestId, UUID branchId, LocalDate receivedDate, String source, String currency,
				String notes, List<LegacyLine> lines) {}
			var typed = json.readValue(json.writeValueAsString(request), com.primeroot.platform.inventory.InventoryDtos.ReceiptRequest.class);
			var legacyLines = typed.lines().stream().map(line -> new LegacyLine(line.productId(), line.unitId(), line.quantity(),
				line.purchaseUnitCost(), line.measuredBaseQuantity(), line.lotCode(), line.expiryDate())).toList();
			var legacy = new LegacyReceipt(typed.requestId(), typed.branchId(), typed.receivedDate(), typed.source(), typed.currency(), typed.notes(), legacyLines);
			var actor = jdbc.queryForObject("SELECT actor_id FROM stock_operations WHERE id = ?", UUID.class, typed.requestId());
			var legacyHash = com.primeroot.platform.inventory.PostingFingerprint.of(json,
				com.primeroot.platform.inventory.StockOperation.Kind.RECEIPT, actor, legacy);
			assertThat(jdbc.queryForObject("SELECT request_hash FROM stock_operations WHERE id = ?", String.class, typed.requestId())).isEqualTo(legacyHash);
			assertThat(posted.get("movements").get(0).get("grade").isNull()).isTrue();
			assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(201);
			assertThat(admin.get("/ui/stock-entries").body()).contains("Ungraded");
		}
	}

	private String grade(Browser admin, String type, String code, String name, String kind, boolean active) throws Exception {
		var response = admin.mutate("POST", "/api/catalogue/classifications",
			Map.of("code", code, "name", name, "active", active, "produceTypeId", type, "kind", kind));
		assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(201);
		return admin.body(response).get("id").asText();
	}

	@Test
	void receiptCostsUseDeliveredUnitsAndPersistRoundedBatchTotalsWithoutRepricingStock() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var measured = new java.util.HashMap<>(line(product, "CRATE", "2", "MEASURED_COST"));
			measured.put("purchaseUnitCost", "2000");
			measured.put("measuredBaseQuantity", "50");
			var rounded = new java.util.HashMap<>(line(product, "KG", "1", "ROUNDED_COST"));
			rounded.put("purchaseUnitCost", "12.345");
			var grams = new java.util.HashMap<>(line(product, "G", "1000", "GRAM_COST"));
			grams.put("purchaseUnitCost", "0.08");
			var free = new java.util.HashMap<>(line(product, "KG", "1", "FREE_STOCK"));
			free.put("purchaseUnitCost", "0");
			var request = receipt(branch, List.of(measured, rounded, grams, free));
			var response = admin.mutate("POST", "/api/inventory/receipts", request);
			assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(201);
			assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(201);
			var snapshot = admin.body(admin.get("/api/inventory"));
			assertThat(snapshot.get("currency").asText()).isEqualTo("KES");
			var batches = admin.body(admin.get("/api/inventory/batches")).get("batches");
			var batch = find(batches, "lotCode", "MEASURED_COST");
			assertThat(batch.get("currency").asText()).isEqualTo("KES");
			assertThat(batch.get("purchaseUnitCost").asText()).isEqualTo("2000.000000");
			assertThat(batch.get("receivedCost").asText()).isEqualTo("4000.00");
			assertThat(batch.get("baseUnitCost").asText()).isEqualTo("80.000000000000");
			assertThat(find(batches, "lotCode", "ROUNDED_COST").get("receivedCost").asText()).isEqualTo("12.35");
			var gramBatch = find(batches, "lotCode", "GRAM_COST");
			assertThat(gramBatch.get("receivedCost").asText()).isEqualTo("80.00");
			assertThat(gramBatch.get("baseUnitCost").asText()).isEqualTo("80.000000000000");
			var freeBatch = find(batches, "lotCode", "FREE_STOCK");
			assertThat(freeBatch.get("currency").asText()).isEqualTo("KES");
			assertThat(freeBatch.get("receivedCost").asText()).isEqualTo("0.00");
			var batchId = batch.get("id").asText();
			assertThat(admin.mutate("POST", "/api/inventory/spoilage", change(branch, batchId, "10", "Bruising")).statusCode()).isEqualTo(200);
			batch = find(admin.body(admin.get("/api/inventory/batches")).get("batches"), "id", batchId);
			assertThat(batch.get("quantity").asText()).isEqualTo("40.000000");
			assertThat(batch.get("receivedCost").asText()).isEqualTo("4000.00");
			assertThat(batch.get("baseUnitCost").asText()).isEqualTo("80.000000000000");
			measured.put("purchaseUnitCost", "2001");
			assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(409);
			assertThat(count("stock_batches")).isEqualTo(4);
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void missingNegativeOrOversizedCostsAndWrongCurrenciesRejectTheEntireReceipt() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var invalid = new java.util.HashMap<>(line(product, "KG", "1", "INVALID_COST"));
			invalid.remove("purchaseUnitCost");
			assertThat(admin.mutate("POST", "/api/inventory/receipts",
				receipt(branch, List.of(line(product, "KG", "1", "VALID"), invalid))).statusCode()).isEqualTo(400);
			for (var cost : List.of("-0.01", "1.1234567", "10000000000000")) {
				invalid.put("purchaseUnitCost", cost);
				assertThat(admin.mutate("POST", "/api/inventory/receipts",
					receipt(branch, List.of(line(product, "KG", "1", "VALID"), invalid))).statusCode()).isEqualTo(400);
			}
			var request = new java.util.HashMap<>(receipt(branch, List.of(line(product, "KG", "1", "VALID"))));
			for (var currency : List.of("USD", "AAA", "XXX", "")) {
				request.put("currency", currency);
				assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(400);
			}
			request.remove("currency");
			assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(400);
			assertThat(count("stock_operations")).isZero();
			assertThat(count("stock_batches")).isZero();
			assertThat(count("stock_movements")).isZero();
			assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'STOCK_RECEIPT'", Integer.class)).isZero();
		}
	}

	@Test
	void legacyBatchCostsRemainUnknownWhenStockChangesAndAreLabelledClearly() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var posted = postReceipt(admin, branch, product, "10");
			var batchId = posted.get("movements").get(0).get("batchId").asText();
			jdbc.update("UPDATE stock_batches SET currency = NULL, purchase_unit_cost = NULL, received_cost = NULL WHERE id = ?", UUID.fromString(batchId));
			assertThat(admin.mutate("POST", "/api/inventory/spoilage", change(branch, batchId, "1", "Legacy batch loss")).statusCode()).isEqualTo(200);
			var batch = find(admin.body(admin.get("/api/inventory/batches")).get("batches"), "id", batchId);
			assertThat(batch.get("quantity").asText()).isEqualTo("9.000000");
			for (var field : List.of("currency", "purchaseUnitCost", "receivedCost", "baseUnitCost")) {
				assertThat(batch.get(field).isNull()).as(field).isTrue();
			}
			assertThat(admin.get("/ui/stock-entries").body()).contains("Cost unknown");
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void multiLineReceiptsSnapshotConversionsAndRetriesNeverDuplicateStock() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var packaging = admin.mutate("PUT", "/api/catalogue/packaging", Map.of("productId", product,
				"unitId", unit("CRATE"), "quantityInBaseUnit", "20.123456"));
			assertThat(packaging.statusCode()).isEqualTo(200);
			var measured = new java.util.HashMap<>(line(product, "BAG", "2", "MEASURED"));
			measured.put("measuredBaseQuantity", "17.345678");
			var request = new java.util.HashMap<>(receipt(branch, List.of(line(product, "CRATE", "2", "FIXED"), measured,
				line(product, "G", "1250", "GRAMS"))));
			request.put("source", "Farm, notes=Manual");
			request.put("notes", "Note");
			var posted = admin.mutate("POST", "/api/inventory/receipts", request);
			assertThat(posted.statusCode()).withFailMessage(posted.body()).isEqualTo(201);
			assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(201);
			assertThat(count("stock_operations")).isEqualTo(1);
			assertThat(count("stock_batches")).isEqualTo(3);
			assertThat(count("stock_movements")).isEqualTo(3);
			assertThat(admin.mutateWithIfMatch("PUT", "/api/catalogue/packaging", Map.of("productId", product,
				"unitId", unit("CRATE"), "quantityInBaseUnit", 25),
				packaging.headers().firstValue("ETag").orElseThrow()).statusCode()).isEqualTo(200);
			var snapshot = admin.body(admin.get("/api/inventory"));
			assertThat(snapshot.get("balances").get(0).get("current").asText()).isEqualTo("58.842590");
			assertThat(snapshot.has("batches")).isFalse();
			var batchPage = admin.body(admin.get("/api/inventory/batches?search=FIXED"));
			var fixed = find(batchPage.get("batches"), "lotCode", "FIXED");
			var allBatches = admin.body(admin.get("/api/inventory/batches"));
			assertThat(fixed.get("conversionNumerator").asText()).isEqualTo("20.123456");
			assertThat(fixed.get("receivedQuantity").asText()).isEqualTo("40.246912");
			assertThat(find(allBatches.get("batches"), "lotCode", "MEASURED").get("measured").asBoolean()).isTrue();
			var changed = new java.util.HashMap<>(request);
			changed.put("source", "Farm");
			changed.put("notes", "Manual, notes=Note");
			assertThat(admin.mutate("POST", "/api/inventory/receipts", changed).statusCode()).isEqualTo(409);
			assertThat(count("stock_operations")).isEqualTo(1);
			for (var path : List.of("/home", "/ui/stock-entries", "/ui/stock", "/ui/reports")) {
				var page = admin.get(path);
				assertThat(page.statusCode()).as(path).withFailMessage(page.body()).isEqualTo(200);
			}
			assertThat(admin.get("/ui/stock-entries").body()).contains("40.246912 KG", "Actual measured quantity", "17.345678 KG");
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void batchDetailsAreSearchableAndPaginatedSeparatelyFromInventorySnapshots() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			for (int offset : List.of(0, 50, 100)) {
				var end = Math.min(offset + 50, 101);
				var lines = java.util.stream.IntStream.range(offset, end)
					.mapToObj(index -> line(product, "KG", "1", "LOT-" + index)).toList();
				assertThat(admin.mutate("POST", "/api/inventory/receipts", receipt(branch, lines)).statusCode()).isEqualTo(201);
			}

			var snapshot = admin.body(admin.get("/api/inventory"));
			assertThat(snapshot.has("batches")).isFalse();
			assertThat(snapshot.get("balances").get(0).get("current").asText()).isEqualTo("101.000000");
			var firstPage = admin.body(admin.get("/api/inventory/batches?page=0"));
			var secondPage = admin.body(admin.get("/api/inventory/batches?page=1"));
			assertThat(firstPage.get("batches").size()).isEqualTo(100);
			assertThat(firstPage.get("totalElements").asInt()).isEqualTo(101);
			assertThat(secondPage.get("batches").size()).isEqualTo(1);
			assertThat(admin.body(admin.get("/api/inventory/batches?search=lot-100")).get("batches").size()).isEqualTo(1);
		}
	}

	@Test
	void invalidReceiptLinesRollbackTheEntirePostingAndQuantitiesAreValidated() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			for (var invalidLine : List.of(line(product, "PIECE", "1", "BAD"),
					line(product, "BAG", "1", "NO_FIXED_FACTOR"), line(product, "G", "0.000001", "ROUNDS_TO_ZERO"),
					line(product, "KG", "-1", "NEGATIVE"))) {
				assertThat(admin.mutate("POST", "/api/inventory/receipts",
					receipt(branch, List.of(line(product, "KG", "10", "VALID"), invalidLine))).statusCode()).isEqualTo(400);
			}
			var expiry = new java.util.HashMap<>(line(product, "KG", "1", "BAD_EXPIRY"));
			expiry.put("expiryDate", today.minusDays(1).toString());
			assertThat(admin.mutate("POST", "/api/inventory/receipts", receipt(branch, List.of(expiry))).statusCode()).isEqualTo(400);
			var request = new java.util.HashMap<>(receipt(branch, List.of(line(product, "KG", "1", "FUTURE"))));
			request.put("receivedDate", today.plusDays(1).toString());
			assertThat(admin.mutate("POST", "/api/inventory/receipts", request).statusCode()).isEqualTo(400);
			assertThat(count("stock_operations")).isZero();
			assertThat(count("stock_batches")).isZero();
			assertThat(count("stock_movements")).isZero();
			assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'STOCK_RECEIPT'", Integer.class)).isZero();
		}
	}

	@Test
	void spoilageCorrectionsAndReversalsPreserveAnImmutableNonnegativeLedger() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var received = postReceipt(admin, branch, product, "10");
			var movement = received.get("movements").get(0);
			var batch = movement.get("batchId").asText();
			var spoilRequest = change(branch, batch, "3", "Bruising");
			var spoiled = admin.mutate("POST", "/api/inventory/spoilage", spoilRequest);
			assertThat(spoiled.statusCode()).isEqualTo(200);
			assertThat(admin.mutate("POST", "/api/inventory/spoilage", spoilRequest).statusCode()).isEqualTo(200);
			assertThat(admin.mutate("POST", "/api/inventory/spoilage", change(branch, batch, "-1", "Bad sign")).statusCode()).isEqualTo(400);
			assertThat(admin.mutate("POST", "/api/inventory/adjustments", change(branch, batch, "0", "No change")).statusCode()).isEqualTo(400);
			assertThat(admin.mutate("POST", "/api/inventory/adjustments", change(branch, batch, "-8", "Too much")).statusCode()).isEqualTo(409);
			var receiptReverse = reverse(branch, movement.get("id").asText(), "Incorrect receipt");
			assertThat(admin.mutate("POST", "/api/inventory/reversals", receiptReverse).statusCode()).isEqualTo(409);
			var spoilId = admin.body(spoiled).get("movements").get(0).get("id").asText();
			var reversal = reverse(branch, spoilId, "Wrong batch selected");
			var reversed = admin.mutate("POST", "/api/inventory/reversals", reversal);
			assertThat(reversed.statusCode()).isEqualTo(200);
			assertThat(admin.mutate("POST", "/api/inventory/reversals", reversal).statusCode()).isEqualTo(200);
			assertThat(admin.mutate("POST", "/api/inventory/reversals", reverse(branch, spoilId, "Again")).statusCode()).isEqualTo(409);
			var reverseId = admin.body(reversed).get("movements").get(0).get("id").asText();
			assertThat(admin.mutate("POST", "/api/inventory/reversals", reverse(branch, reverseId, "Reverse reversal")).statusCode()).isEqualTo(409);
			assertThat(admin.mutate("POST", "/api/inventory/reversals", receiptReverse).statusCode()).isEqualTo(200);
			assertThat(count("stock_movements")).isEqualTo(4);
			assertThat(jdbc.queryForObject("SELECT quantity FROM stock_batches WHERE id = ?", BigDecimal.class, UUID.fromString(batch)))
				.isEqualByComparingTo("0");
			assertThat(admin.mutate("POST", "/api/inventory/adjustments", change(branch, batch, "2.123456", "Count correction")).statusCode()).isEqualTo(200);
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void stockReportsAreReadOnlyEvenForAdministratorsAndKeepMovementFiltersWhenPaging() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			postReceipt(admin, branch, product, "10");
			for (int receipt = 0; receipt < 2; receipt++) {
				var lines = java.util.stream.IntStream.range(0, 50)
					.mapToObj(index -> line(product, "KG", "1", "REPORT_" + index)).toList();
				assertThat(admin.mutate("POST", "/api/inventory/receipts", receipt(branch, lines)).statusCode()).isEqualTo(201);
			}
			var filters = "?start=" + today + "&end=" + today + "&branchId=" + branch;
			var levels = admin.get("/ui/reports/stock" + filters);
			assertThat(levels.statusCode()).withFailMessage(levels.body()).isEqualTo(200);
			assertThat(levels.body()).contains("Stock levels report", "110.000000 KG", "KES 80.00", "As of interval end",
				"action=\"/ui/reports/stock\"",
				"/ui/reports/stock?start=" + today + "&amp;end=" + today + "&amp;branchId=" + branch + "&amp;page=0&amp;batchPage=1")
				.doesNotContain("data-stock=", "data-reverse", "data-threshold", "id=\"stock-history\"");
			var olderBatches = admin.get("/ui/reports/stock" + filters + "&batchPage=1");
			assertThat(olderBatches.statusCode()).withFailMessage(olderBatches.body()).isEqualTo(200);
			assertThat(olderBatches.body()).contains("KES 800.00",
				"/ui/reports/stock?start=" + today + "&amp;end=" + today + "&amp;branchId=" + branch + "&amp;page=0&amp;batchPage=0");
			var movements = admin.get("/ui/reports/stock-movements" + filters);
			assertThat(movements.statusCode()).withFailMessage(movements.body()).isEqualTo(200);
			assertThat(movements.body()).contains("Stock movements report", "101 movements",
				"/ui/reports/stock-movements?start=" + today + "&amp;end=" + today + "&amp;branchId=" + branch + "&amp;page=1")
				.doesNotContain("data-stock=", "data-reverse", "data-threshold", "id=\"stock-batches\"");
			var next = admin.get("/ui/reports/stock-movements" + filters + "&page=1");
			assertThat(next.statusCode()).withFailMessage(next.body()).isEqualTo(200);
			assertThat(next.body()).contains(
				"/ui/reports/stock-movements?start=" + today + "&amp;end=" + today + "&amp;branchId=" + branch + "&amp;page=0");
			var operations = admin.get("/ui/stock");
			assertThat(operations.body()).contains("data-stock=\"spoilage\"", "data-stock=\"adjustments\"",
				"data-stock=\"reversals\"", "data-stock=\"thresholds\"", "id=\"stock-history\"",
				"Find a batch", "name=\"batchSearch\"", "Next batches")
				.doesNotContain("As of interval end", "id=\"stock-batches\"");
			var selectedBatch = admin.get("/ui/stock" + filters + "&batchSearch=LOT");
			assertThat(selectedBatch.statusCode()).withFailMessage(selectedBatch.body()).isEqualTo(200);
			assertThat(selectedBatch.body()).contains("1 matching batches", "10.000000 KG)");
		}
	}

	@Test
	void inventoryPermissionsAndBranchScopeApplyToQueriesMutationsAndUi() throws Exception {
		try (var admin = browser(); var viewer = browser(); var operator = browser(); var auditor = browser()) {
			admin.adminLogin();
			var north = branch(admin, "NORTH");
			var south = branch(admin, "SOUTH");
			var product = product(admin);
			var northMovement = postReceipt(admin, north, product, "10").get("movements").get(0);
			var southMovement = postReceipt(admin, south, product, "20").get("movements").get(0);
			for (var subject : List.of("stock-viewer", "stock-operator")) {
				assertThat(admin.mutate("POST", "/api/users", Map.of("username", subject, "fullName", subject,
					"subject", subject, "allBranches", false, "branchIds", Set.of(north))).statusCode()).isEqualTo(201);
			}
			assertThat(viewer.login("stock-viewer", List.of("STOCK_VIEW"), OidcTestProvider.Fault.NONE).statusCode()).isEqualTo(200);
			assertThat(viewer.get("/api/catalogue").statusCode()).isEqualTo(403);
			assertThat(viewer.get("/api/inventory").body()).contains("NORTH").doesNotContain("SOUTH");
			assertThat(viewer.get("/api/inventory?branchId=" + south).statusCode()).isEqualTo(403);
			var viewPage = viewer.get("/ui/stock-entries");
			assertThat(viewPage.statusCode()).isEqualTo(200);
			assertThat(viewPage.body()).doesNotContain("data-stock=\"receipts\"", "data-stock=\"adjustments\"");
			for (var path : List.of("/ui/reports/stock", "/ui/reports/stock-movements")) {
				var report = viewer.get(path);
				assertThat(report.statusCode()).as(path).withFailMessage(report.body()).isEqualTo(200);
				assertThat(report.body()).contains("NORTH").doesNotContain("SOUTH", "data-stock=", "data-reverse",
					"data-threshold", "href=\"/ui/reports/audit\"", "href=\"/ui/stock-entries\"");
				assertThat(viewer.get(path + "?branchId=" + south).statusCode()).as(path).isEqualTo(403);
			}
			assertThat(viewer.get("/ui/reports/audit").statusCode()).isEqualTo(403);
			assertThat(admin.mutate("POST", "/api/users", Map.of("username", "auditor", "fullName", "Auditor",
				"subject", "audit-only", "allBranches", true, "branchIds", Set.of())).statusCode()).isEqualTo(201);
			assertThat(auditor.login("audit-only", List.of("AUDIT_VIEW"), OidcTestProvider.Fault.NONE).statusCode()).isEqualTo(200);
			var audit = auditor.get("/ui/reports/audit");
			assertThat(audit.statusCode()).isEqualTo(200);
			assertThat(audit.body()).contains("Audit activity report").doesNotContain("href=\"/ui/reports/stock\"");
			for (var path : List.of("/ui/reports/stock", "/ui/reports/stock-movements")) {
				assertThat(auditor.get(path).statusCode()).as(path).isEqualTo(403);
			}
			assertThat(viewer.mutate("POST", "/api/inventory/receipts",
				receipt(north, List.of(line(product, "KG", "1", "FORBIDDEN")))).statusCode()).isEqualTo(403);
			assertThat(operator.login("stock-operator", List.of("STOCK_VIEW", "STOCK_RECEIVE", "STOCK_SPOILAGE", "STOCK_ADJUST"),
				OidcTestProvider.Fault.NONE).statusCode()).isEqualTo(200);
			assertThat(operator.mutate("POST", "/api/inventory/receipts",
				receipt(south, List.of(line(product, "KG", "1", "FORBIDDEN")))).statusCode()).isEqualTo(403);
			assertThat(operator.mutate("POST", "/api/inventory/spoilage",
				change(north, southMovement.get("batchId").asText(), "1", "Wrong branch batch")).statusCode()).isEqualTo(404);
			assertThat(operator.mutate("POST", "/api/inventory/reversals",
				reverse(north, southMovement.get("id").asText(), "Wrong branch movement")).statusCode()).isEqualTo(404);
			var uri = java.net.URI.create("http://localhost:" + port + "/api/inventory/spoilage");
			assertThat(operator.send("POST", uri, change(north, northMovement.get("batchId").asText(), "1", "Missing CSRF"), null)
				.statusCode()).isEqualTo(403);
			assertThat(operator.mutate("POST", "/api/inventory/spoilage",
				change(north, northMovement.get("batchId").asText(), "1", "Damaged")).statusCode()).isEqualTo(200);
		}
	}

	@Test
	void competingDeductionsAndDuplicateReceiptSubmissionsAreSerialized() throws Exception {
		try (var admin = browser(); var other = browser(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			admin.adminLogin();
			other.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var batch = postReceipt(admin, branch, product, "10").get("movements").get(0).get("batchId").asText();
			var start = new CountDownLatch(1);
			var first = executor.submit(() -> { start.await(); return admin.mutate("POST", "/api/inventory/spoilage", change(branch, batch, "7", "First")).statusCode(); });
			var second = executor.submit(() -> { start.await(); return other.mutate("POST", "/api/inventory/spoilage", change(branch, batch, "7", "Second")).statusCode(); });
			start.countDown();
			assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
			assertThat(jdbc.queryForObject("SELECT quantity FROM stock_batches WHERE id = ?", BigDecimal.class, UUID.fromString(batch)))
				.isEqualByComparingTo("3");
			var request = receipt(branch, List.of(line(product, "KG", "5", "RETRY")));
			var retryStart = new CountDownLatch(1);
			var retry1 = executor.submit(() -> { retryStart.await(); return admin.mutate("POST", "/api/inventory/receipts", request).statusCode(); });
			var retry2 = executor.submit(() -> { retryStart.await(); return other.mutate("POST", "/api/inventory/receipts", request).statusCode(); });
			retryStart.countDown();
			assertThat(List.of(retry1.get(20, TimeUnit.SECONDS), retry2.get(20, TimeUnit.SECONDS))).containsOnly(201);
			assertThat(count("stock_batches")).isEqualTo(2);
			assertThat(count("stock_operations")).isEqualTo(3);
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void dashboardSeparatesCurrentStockFromAsOfBalancesAndComparesPostingIntervals() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var previous = postReceipt(admin, branch, product, "20");
			movePosting(previous.get("id").asText(), today.minusDays(1), 0);
			var previousSpoilage = admin.body(admin.mutate("POST", "/api/inventory/spoilage",
				change(branch, previous.get("movements").get(0).get("batchId").asText(), "5", "Yesterday's damage")));
			movePosting(previousSpoilage.get("id").asText(), today.minusDays(1), 60);
			var current = postReceipt(admin, branch, product, "10");
			movePosting(current.get("id").asText(), today, 0);
			var spoiled = admin.body(admin.mutate("POST", "/api/inventory/spoilage",
				change(branch, current.get("movements").get(0).get("batchId").asText(), "2", "Today's damage")));
			movePosting(spoiled.get("id").asText(), today, 60);
			var balance = admin.body(admin.get("/api/inventory?start=" + today + "&end=" + today)).get("balances").get(0);
			assertThat(balance.get("current").asText()).isEqualTo("23.000000");
			assertThat(balance.get("receipts").asText()).isEqualTo("10.000000");
			assertThat(balance.get("previousReceipts").asText()).isEqualTo("20.000000");
			assertThat(balance.get("spoilage").asText()).isEqualTo("2.000000");
			assertThat(balance.get("previousSpoilage").asText()).isEqualTo("5.000000");
			var historical = admin.body(admin.get("/api/inventory?start=" + today.minusDays(1) + "&end=" + today.minusDays(1)));
			assertThat(historical.get("balances").get(0).get("asOf").asText()).isEqualTo("15.000000");
			assertThat(historical.get("balances").get(0).get("current").asText()).isEqualTo("23.000000");
			assertThat(historical.get("movementCount").asInt()).isEqualTo(2);
			assertThat(admin.get("/api/inventory?start=" + today).statusCode()).isEqualTo(400);
			assertThat(admin.get("/api/inventory?page=-1").statusCode()).isEqualTo(400);
			assertThat(admin.get("/ui/stock?start=" + today + "&end=" + today + "&branchId=" + branch).body()).contains("23.000000 KG");
			var historicalDashboard = admin.get("/home?month=2024-02").body();
			assertThat(historicalDashboard).contains("id=\"current-stock\"", "data-quantity=\"23.000000\"", "data-unit=\"KG\"");
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void dashboardStockTotalsUseTheDisplayedPreviousMonth() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var jan1 = postReceipt(admin, branch, product, "10");
			movePosting(jan1.get("id").asText(), LocalDate.of(2024, 1, 1), 0);
			var jan3 = postReceipt(admin, branch, product, "20");
			movePosting(jan3.get("id").asText(), LocalDate.of(2024, 1, 3), 0);
			var jan1Spoilage = admin.body(admin.mutate("POST", "/api/inventory/spoilage",
				change(branch, jan1.get("movements").get(0).get("batchId").asText(), "1", "Jan 1 damage")));
			movePosting(jan1Spoilage.get("id").asText(), LocalDate.of(2024, 1, 1), 60);
			var jan3Spoilage = admin.body(admin.mutate("POST", "/api/inventory/spoilage",
				change(branch, jan3.get("movements").get(0).get("batchId").asText(), "2", "Jan 3 damage")));
			movePosting(jan3Spoilage.get("id").asText(), LocalDate.of(2024, 1, 3), 60);

			var dashboard = admin.get("/home?month=2024-02").body();
			assertThat(dashboard).contains("0 / 30.000000 KG", "0 / 3.000000 KG");
		}
	}

	@Test
	void thresholdsUseVersionPreconditionsAndExpiryAlertsOnlyIncludeAvailableBatches() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var threshold = Map.of("branchId", branch, "productId", product, "minimumQuantity", "10", "expectedVersion", -1);
			assertThat(admin.mutate("PUT", "/api/inventory/thresholds", threshold).statusCode()).isEqualTo(200);
			assertThat(admin.mutate("PUT", "/api/inventory/thresholds", threshold).statusCode()).isEqualTo(412);
			var snapshot = admin.body(admin.get("/api/inventory"));
			assertThat(snapshot.get("lowStockCount").asInt()).isEqualTo(1);
			assertThat(snapshot.get("balances").get(0).get("current").asText()).isEqualTo("0");
			var line = new java.util.HashMap<>(line(product, "KG", "12", "EXPIRING"));
			line.put("expiryDate", today.plusDays(3).toString());
			var posted = admin.body(admin.mutate("POST", "/api/inventory/receipts", receipt(branch, List.of(line))));
			var batch = posted.get("movements").get(0).get("batchId").asText();
			snapshot = admin.body(admin.get("/api/inventory"));
			assertThat(snapshot.get("nearExpiryCount").asInt()).isEqualTo(1);
			assertThat(snapshot.get("lowStockCount").asInt()).isZero();
			assertThat(admin.mutate("PUT", "/api/inventory/thresholds", Map.of("branchId", branch, "productId", product,
				"minimumQuantity", "15", "expectedVersion", 0)).statusCode()).isEqualTo(200);
			assertThat(admin.mutate("PUT", "/api/inventory/thresholds", Map.of("branchId", branch, "productId", product,
				"minimumQuantity", "0", "expectedVersion", 0)).statusCode()).isEqualTo(412);
			assertThat(admin.mutate("POST", "/api/inventory/spoilage", change(branch, batch, "12", "Expired")).statusCode()).isEqualTo(200);
			assertThat(admin.body(admin.get("/api/inventory")).get("nearExpiryCount").asInt()).isZero();
			assertThat(admin.get("/home").body()).contains("Low-stock alerts", "<strong>1</strong>", "0 batches expired");
		}
	}

	@Test
	void inactiveDefinitionsBlockReceivingButDoNotStrandExistingStock() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			var received = postReceipt(admin, branch, product, "2");
			var catalogue = admin.body(admin.get("/api/catalogue"));
			var type = catalogue.get("types").get(0).get("id").asText();
			var version = find(catalogue.get("products"), "id", product).get("version").asLong();
			assertThat(admin.mutateWithIfMatch("PUT", "/api/catalogue/products/" + product, Map.of("code", "TOMATO_KG",
				"name", "Tomatoes", "active", false, "produceTypeId", type, "baseUnitId", unit("KG")),
				"\"" + version + "\"").statusCode()).isEqualTo(200);
			assertThat(admin.mutate("POST", "/api/inventory/receipts",
				receipt(branch, List.of(line(product, "KG", "1", "INACTIVE")))).statusCode()).isEqualTo(400);
			var etag = admin.get("/api/branches/" + branch).headers().firstValue("ETag").orElseThrow();
			assertThat(admin.mutateWithIfMatch("PUT", "/api/branches/" + branch,
				Map.of("code", "MAIN", "name", "MAIN", "active", false), etag).statusCode()).isEqualTo(200);
			var batch = received.get("movements").get(0).get("batchId").asText();
			assertThat(admin.mutate("POST", "/api/inventory/spoilage",
				change(branch, batch, "1", "Dispose of discontinued stock")).statusCode()).isEqualTo(200);
			assertThat(admin.body(admin.get("/api/inventory")).get("balances").get(0).get("current").asText())
				.isEqualTo("1.000000");
			assertLedgerMatchesBatches();
		}
	}

	@Test
	void convertedAndRunningBatchQuantitiesCannotOverflowStorage() throws Exception {
		try (var admin = browser()) {
			admin.adminLogin();
			var branch = branch(admin, "MAIN");
			var product = product(admin);
			assertThat(admin.mutate("PUT", "/api/catalogue/packaging", Map.of("productId", product,
				"unitId", unit("CRATE"), "quantityInBaseUnit", "2")).statusCode()).isEqualTo(200);
			assertThat(admin.mutate("POST", "/api/inventory/receipts", receipt(branch,
				List.of(line(product, "CRATE", "9999999999999.999999", "OVERFLOW")))).statusCode()).isEqualTo(400);
			var received = postReceipt(admin, branch, product, "9999999999999.999999");
			var batch = received.get("movements").get(0).get("batchId").asText();
			assertThat(admin.mutate("POST", "/api/inventory/adjustments",
				change(branch, batch, "0.000001", "Would overflow")).statusCode()).isEqualTo(400);
			assertThat(count("stock_operations")).isEqualTo(1);
			assertLedgerMatchesBatches();
		}
	}

	private String branch(Browser admin, String code) throws Exception {
		var response = admin.mutate("POST", "/api/branches", Map.of("code", code, "name", code, "active", true));
		assertThat(response.statusCode()).isEqualTo(201);
		return admin.body(response).get("id").asText();
	}

	private String product(Browser admin) throws Exception {
		var type = admin.body(admin.mutate("POST", "/api/catalogue/types",
			Map.of("code", "TOMATO", "name", "Tomatoes", "active", true))).get("id").asText();
		var response = admin.mutate("POST", "/api/catalogue/products", Map.of("code", "TOMATO_KG",
			"name", "Tomatoes", "active", true, "produceTypeId", type, "baseUnitId", unit("KG")));
		assertThat(response.statusCode()).isEqualTo(201);
		return admin.body(response).get("id").asText();
	}

	private String unit(String code) {
		return jdbc.queryForObject("SELECT id FROM units_of_measure WHERE code = ?", UUID.class, code).toString();
	}

	private Map<String, Object> line(String product, String unit, String quantity, String lot) {
		return Map.of("productId", product, "unitId", unit(unit), "quantity", quantity, "lotCode", lot, "purchaseUnitCost", "80");
	}

	private Map<String, Object> receipt(String branch, List<Map<String, Object>> lines) {
		return Map.of("requestId", UUID.randomUUID().toString(), "branchId", branch, "receivedDate", today.toString(),
			"source", "Farm delivery", "currency", "KES", "lines", lines);
	}

	private JsonNode postReceipt(Browser admin, String branch, String product, String quantity) throws Exception {
		var response = admin.mutate("POST", "/api/inventory/receipts", receipt(branch, List.of(line(product, "KG", quantity, "LOT"))));
		assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(201);
		return admin.body(response);
	}

	private Map<String, Object> change(String branch, String batch, String quantity, String reason) {
		return Map.of("requestId", UUID.randomUUID().toString(), "branchId", branch, "batchId", batch, "quantity", quantity, "reason", reason);
	}

	private Map<String, Object> reverse(String branch, String movement, String reason) {
		return Map.of("requestId", UUID.randomUUID().toString(), "branchId", branch, "movementId", movement, "reason", reason);
	}

	private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }

	private JsonNode find(JsonNode rows, String field, String value) {
		for (var row : rows) if (row.get(field).asText().equals(value)) return row;
		throw new AssertionError("Missing record " + value);
	}

	private void movePosting(String id, LocalDate date, long seconds) {
		jdbc.update("UPDATE stock_operations SET posted_at = ? WHERE id = ?",
			date.atStartOfDay().plusSeconds(seconds).atOffset(ZoneOffset.UTC), UUID.fromString(id));
	}

	private void assertLedgerMatchesBatches() {
		assertThat(jdbc.queryForObject("""
			SELECT COUNT(*) FROM stock_batches b WHERE b.quantity < 0 OR b.quantity <>
			(SELECT COALESCE(SUM(m.quantity), 0) FROM stock_movements m WHERE m.batch_id = b.id)
			""", Integer.class)).isZero();
	}
}
