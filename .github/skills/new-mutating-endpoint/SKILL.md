---
name: new-mutating-endpoint
description: Use when adding or modifying a business operation, controller endpoint, or service mutation in Prime Root (inventory, sales, transfers, expenses, catalogue, or user/branch administration).
---

# Checklist: Adding a State-Mutating Endpoint

Follow the repository's root `AGENTS.md` and inspect the nearest existing controller/service/tests before choosing the operation's contract.

## 1. Security, CSRF & Permission Scope
- Enforce exact granular `app_roles` codes from `Permission.java`, never composite roles such as `ADMIN` or `OPERATIONS`.
- Enforce the caller's local branch scope for branch-scoped operations; preserve global-only administration checks where required.
- Reject inactive branches unless the existing workflow explicitly supports them (for example, receiving an already-dispatched transfer). Do not broaden exceptions.
- Preserve CSRF protection for browser mutations and the narrow existing signed-webhook exception. API errors use `application/problem+json` without secrets.
- Require `PROFIT_VIEW` for carrying values, COGS, and profit, with server-side JSON/HTML masking. Preserve only the documented `STOCK_VIEW` exception for original inventory receipt costs.

## 2. Idempotency & Concurrency Control
- Transactional ledger commands require a client UUID `requestId` fingerprinted against actor and normalized payload. An identical retry must not repeat side effects; mismatched payload/actor must return `409`.
- Do not assume every POST is a ledger command: administration, session operations, and read-only quotes have different existing contracts.
- Preserve optimistic concurrency according to the module, not HTTP verb. Administration/catalogue updates use quoted `If-Match` versions and updated `ETag` responses (`428` missing, `412` stale). Inventory thresholds and supported date corrections use payload `expectedVersion`; preserve their existing validation/status behavior.
- Acquire pessimistic branch locks before mutable balance checks, idempotency checks, and ledger posting. When more than one branch is involved, acquire locks in deterministic UUID order.

## 3. Precision, Corrections & Audit
- Use `BigDecimal` for quantities, conversion factors, and monetary values; serialize decimal DTO fields as strings rather than binary floating-point numbers.
- Keep currencies separate and preserve unknown legacy costs as `null`, never zero.
- Do not physically delete posted ledger records or silently overwrite economic facts. Use reasoned, audited reversals/voids; preserve supported business-date corrections with their expected-version checks and correction history.
- Session-only operations such as clearing chat history are not business-ledger deletion.
- Persist each business mutation's `AuditEvent` in the same transaction. Never log secrets, passwords, or tokens.

## 4. Verification
- Add focused integration tests for the changed contract: authentication/permission and branch rejection, CSRF, replay/mismatch for ledger commands, or missing/stale versions for optimistic updates.
- Cover concurrency and atomic audit persistence where the change affects them; test supported correction reasons/history when applicable.
- Run `.\mvnw.cmd "-Dtest=<YourIntegrationTests>" test` on Windows or the equivalent `./mvnw` command elsewhere.
- Use disposable test resources only; never disable validation/security or change a running service to make tests pass.
