# AGENTS.md — Prime Root (produce-platform)

## Stack & Build Commands
- **Runtime:** Java 25 (`JAVA_HOME` must point to JDK 25), Maven Wrapper (`./mvnw` or `.\mvnw.cmd`).
- **Database:** PostgreSQL in production/local dev; H2 in PostgreSQL compatibility mode with a local signed OIDC provider for automated tests (no Docker required).
- **Run full verification:** `./mvnw clean verify`
- **Run targeted tests:** `./mvnw "-Dtest=SalesIntegrationTests,TransferIntegrationTests" test`
- **Browser tests:** Opt-in via `"-Dui.browser=/path/to/chrome"`. Never assume a browser binary is installed unless configured.
- **Windows equivalents:** `.\mvnw.cmd clean verify` and `.\mvnw.cmd "-Dtest=SalesIntegrationTests,TransferIntegrationTests" test`. Use an absolute installed Chromium executable for `ui.browser`.
- **PostgreSQL tests:** Opt-in via `PG_TEST_URL` and the test credentials documented in `README.md`. Use only the isolated loopback database `primeroot_phase4_test`, never a development or business database.
- Run the smallest relevant test set first; use full verification for cross-cutting changes. Report optional suites as skipped unless their prerequisites were configured and they actually ran. Documentation-only changes need path/link and diff checks, not an application test run.

## Core Domain & Architecture Invariants
1. **Authorization & Scope:**
   - Never authorize using Keycloak composite role names (e.g., `ADMIN`) in Java or templates. Enforce the exact granular `app_roles` authorities defined in `Permission.java` (`SALE_CREATE`, `SALES_VIEW`, `PROFIT_VIEW`, etc.).
   - Enforce both permission AND local branch scope (`allBranches` vs. assigned active `user_branches`) for branch-scoped operations; preserve global-only permission checks for global administration.
   - Carrying values, COGS, and profit fields require `PROFIT_VIEW`; mask them server-side in JSON and HTML. Preserve the documented `STOCK_VIEW` exception for original inventory receipt costs without extending it to other financial fields.
2. **Idempotency & Concurrency:**
   - Transactional ledger commands use client-generated UUID `requestId` values validated against actor + payload fingerprints (`409` on mismatch, safe replay without repeating side effects). Administrative, session, and read-only POSTs do not universally use this contract; follow the module's existing API.
   - Acquire branch row locks before reading mutable balances and posting inventory, sales, transfers, or expenses. Lock multiple branches in deterministic UUID order.
   - Preserve each module's optimistic concurrency protocol: administration/catalogue updates use `If-Match` ETags (`428` if missing, `412` if stale); inventory thresholds and audited date corrections use payload `expectedVersion`. Do not replace one with the other merely because the HTTP verb is `PUT` or `POST`.
3. **Financial & Quantity Precision:**
   - Never use `double` or `float`. Use `BigDecimal` internally and serialize all quantities, conversion factors, and monetary amounts as decimal **strings** in JSON.
   - Never combine or convert amounts across currencies (`KES`, etc.). Unknown legacy costs must remain `null` ("Cost unknown"), never `0.00`.
   - All business dates and report intervals operate in **UTC**.
4. **Ledger Immutability:**
   - Never physically delete posted business ledger records or silently rewrite their economic facts. Use explicit reversals/voids with mandatory reasons and audit events. Preserve supported audited business-date corrections and their version checks/history; do not treat these as permission for arbitrary edits.
   - Persist each business mutation's `AuditEvent` in the same database transaction. This does not prohibit legitimate session-only operations such as clearing chat history with `DELETE`.
5. **Frontend & Dependencies:**
   - Server-rendered Thymeleaf + local vanilla JS/CSS + local SVG charts/icons only. Do **not** introduce npm, Node build pipelines, or external CDNs.

## Database & Flyway Rules
- Flyway owns the schema (`spring.jpa.hibernate.ddl-auto=validate`).
- **NEVER edit, rename, or delete existing versioned migration files.** Inspect the current highest version and create a new sequential `V{next}__description.sql` file.
- Every schema change requires a migration integration test verifying data preservation from the prior version.

## Reports
- Preserve each report's documented permissions, filters, and date defaults. `DashboardPeriod` defaults to Monday through today UTC; chat profit defaults to month-to-date. There is no universal current-week default.
- For bounded date-filtered reports, use inclusive start / exclusive end-plus-one-day UTC boundaries and the shared maximum 366-day validation where applicable.
- Compute summary totals over all matching rows with SQL aggregation, not the displayed detail page. Preserve read-only repeatable-read transactions for multi-query report consistency.
- Keep currencies separate and quantities grouped by product/base unit; preserve unknown-cost indicators rather than inventing zero-valued costs.
- Keep `/ui/reports/*` read-only, with local assets and print styling.

## Configuration & Operational Safety
- Use the project's `PRIMEROOT_` environment aliases; generic database, Keycloak, and Azure aliases are not fallback configuration. Never commit or print credentials, tokens, or decrypted handoffs.
- Do not change a running service, live database, persisted OIDC issuer/identity, or repair Flyway history without explicit approval. Use disposable test resources and leave unrelated local work intact.
- Do not disable authorization, CSRF, Flyway validation, browser sandboxing, or tests to make a build pass. Preserve the narrowly scoped signed-webhook CSRF exception; do not broaden it.
- Before opening a PR, follow `.github/pull_request_template.md` and report exactly which validation ran. Keep `CLAUDE.md` and `.github/copilot-instructions.md` as references to this file rather than duplicating policy.
