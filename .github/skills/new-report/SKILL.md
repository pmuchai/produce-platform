---
name: new-report
description: Use when adding or updating a read-only UI report under /ui/reports/* or a JSON reporting endpoint in Prime Root.
---

# Checklist: Building a Scoped Report (UI & API)

Follow the repository's root `AGENTS.md`. Reporting must remain read-only, server-authorized, and consistent across summary/detail queries.

## 1. Access Control & Data Confidentiality
- Enforce the report's exact permission and local branch scope; preserve global-only checks for audit/global administration rather than assuming every report has identical scope.
- Never authorize using composite role names such as `ADMIN` or `FINANCE` in controllers, services, or templates.
- Mask carrying values, COGS, and profit without `PROFIT_VIEW`. Do not extend the documented `STOCK_VIEW` exception for original inventory receipt costs to other financial fields.
- Preserve each report's unknown-cost flags and suppressed totals rather than treating unknown costs as zero.

## 2. Date Boundaries & Grouping Rules
- Use inclusive start and exclusive end-plus-one-day UTC boundaries for date-filtered business reports.
- Preserve the module's documented default: `DashboardPeriod` uses Monday through today UTC, while chat profit uses month-to-date. Do not impose a new default on unrelated reports.
- Reuse shared period validation where applicable, including paired dates, no future/reversed ranges, and the maximum 366-day interval.
- Never sum/convert across currencies. Group financial totals by currency, and quantities by product and compatible base unit.

## 3. Aggregation & Pagination
- Compute summary totals with SQL aggregation over all matching rows, never by summing only the displayed page in Java/JS.
- Preserve read-only repeatable-read transactions where multiple queries build a single report response.
- Preserve existing bounded pagination (normally up to 100 detail rows per page); do not truncate full-report totals to that limit.
- Serialize decimal quantities and monetary amounts as JSON strings.

## 4. UI & Navigation Wiring
- Do not add mutation forms (void, adjust, reverse, edit) to `/ui/reports/*`.
- Use Thymeleaf, local CSS/JS, and local SVG assets; no external CDNs or Node build pipeline.
- Preserve print styling that hides navigation and filter controls. Register new report links in the layout's Reports section.

## 5. Verification
- Add focused integration tests for changed behavior: permission/branch isolation, UTC boundaries/defaults, currency separation, unknown costs, and uncapped totals beyond a detail page where applicable.
- Run the relevant report integration test classes with `.\mvnw.cmd "-Dtest=<RelevantReportTests>" test` on Windows or the equivalent `./mvnw` command elsewhere.
- Use disposable test resources and accurately distinguish executed PostgreSQL/browser checks from optional skipped suites.
