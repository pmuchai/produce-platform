## Summary
<!-- Describe the change and affected phase/module. -->

## Related Issue / Phase
<!-- Link an issue/phase, or state "None". -->

---

## Prime Root Invariant Checklist
<!-- Check only verified, applicable items. Leave inapplicable items unchecked and explain N/A by section. Do not mark skipped tests as passed. -->

### 1. Security, Permissions & Branch Scope
- [ ] Uses exact granular `app_roles` permissions, not Keycloak composite role checks.
- [ ] Enforces local branch scope for branch-scoped operations and global-only checks where required.
- [ ] Masks carrying values, COGS, and profit without `PROFIT_VIEW`; preserves only the documented original receipt-cost exception for `STOCK_VIEW`.
- [ ] Preserves browser CSRF protection and the narrow signed-webhook exception; API errors use `application/problem+json` without leaking secrets.

### 2. Idempotency, Locking & Ledger Safety
- [ ] Transactional ledger commands validate UUID `requestId` against actor + payload fingerprints, replay safely, and reject mismatches with `409`.
- [ ] Preserves the module's concurrency contract: `If-Match`/ETag (`428` missing, `412` stale) or payload `expectedVersion`, as applicable.
- [ ] Acquires branch locks before balance checks/posting; locks multiple branches in deterministic UUID order.
- [ ] Does not delete posted ledger records or silently overwrite economic facts; corrections use reasoned, audited reversals/voids or supported versioned date-correction flows.
- [ ] Commits business changes and their `AuditEvent` in the same transaction.

### 3. Financial, Quantity & UTC Precision
- [ ] Uses `BigDecimal` for amounts, quantities, and conversion factors, with decimal strings in JSON.
- [ ] Separates currencies; preserves unknown legacy costs as `null`, not zero.
- [ ] Preserves UTC business dates, documented report defaults, and inclusive-start/exclusive-end boundaries with applicable 366-day limits.
- [ ] Aggregates report totals over all matching rows, not just a detail page; preserves repeatable-read consistency for multi-query reports.

### 4. Database & Flyway Migrations
- [ ] Leaves existing migrations untouched; schema changes use a new sequential version.
- [ ] Validates new migrations on PostgreSQL and H2 (PostgreSQL mode), including preservation tests for prior-version data.

### 5. Frontend & Dependencies
- [ ] Uses Thymeleaf and local CSS/JS/SVG assets, without a Node build pipeline or external CDNs.
- [ ] Keeps `/ui/reports/*` read-only and preserves print styling.

### Applicability / N/A Notes
<!-- Explain unchecked sections/items. For documentation-only PRs, state that runtime invariants are unchanged and sections 1-5 are N/A. -->

---

## Verification
<!-- Record actual commands/results, including skipped optional suites. Do not check an unexecuted command. -->
- [ ] Relevant targeted tests passed (list commands/results below).
- [ ] Full verification passed: `./mvnw clean verify` or `.\mvnw.cmd clean verify`.
- [ ] Added/updated focused integration or migration tests for changed behavior.
- [ ] Documentation-only: validated referenced paths/links and `git diff --check`; application tests not rerun.

### Commands / Results
<!-- Include PostgreSQL/browser prerequisites if those suites ran, or state that they were skipped. Never include credentials. -->
