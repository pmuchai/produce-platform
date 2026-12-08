---
name: flyway-migration
description: Use when creating or modifying database tables, columns, indexes, views, or constraints in Prime Root.
---

# Checklist: Creating a Flyway Schema Migration

Follow the repository's root `AGENTS.md`. Flyway owns the schema; keep `spring.jpa.hibernate.ddl-auto=validate` and `spring.flyway.clean-disabled=true`.

## 1. File Naming & Immutability
- Inspect `src/main/resources/db/migration/` to find the highest existing `V{N}__*.sql` version.
- Never edit, rename, or delete an existing versioned migration or repair migration history to bypass a mismatch.
- Create the next sequential `V{N+1}__concise_snake_case_description.sql` file.

## 2. SQL Authoring Standards
- Validate SQL on PostgreSQL and H2 in PostgreSQL compatibility mode. Do not add syntax that breaks either supported path.
- Store and interpret business dates/timestamps in UTC, independent of the database session time zone.
- Use explicit `NUMERIC`/`DECIMAL` precision matching the affected domain and DTO/entity constraints. Inspect existing columns: quantities/unit costs and accumulated financial totals can require different precisions; do not impose one scale on every amount.
- Never reset business tables or invent backfilled financial values. Preserve nullable legacy costs (`NULL` means unknown), and use all-or-none/nonnegative constraints where the domain requires them.
- Add appropriate foreign keys, unique constraints, and indexes for branch/date filtering.

## 3. Verification
- Update entities/repositories to match the new schema so Hibernate validation passes.
- Add or update a `*MigrationTests.java` test that migrates representative prior-version data to the new version and verifies affected identities, branches, ledger rows, and unknown costs remain intact.
- Run `.\mvnw.cmd "-Dtest=*MigrationTests" test` on Windows or `./mvnw "-Dtest=*MigrationTests" test` elsewhere.
- Run relevant PostgreSQL checks only against the disposable loopback `primeroot_phase4_test` database configured per `README.md`. Never point migration tests at a live/development business database.
- Report PostgreSQL checks as skipped if their prerequisites were not configured; an H2 pass is not PostgreSQL validation.
