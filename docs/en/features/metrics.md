# Metrics System (V1)

Homedir records interaction events and persists them asynchronously to provide insights via the Admin Dashboard.

## Overview
- **Storage**: `data/metrics-v2.json` (preferred; falls back to legacy `metrics-v1.json`). Atomic writes, configurable flush interval.
- **Display**: Admin Dashboard (`/private/admin`).
- **Privacy**: No PII in exports; aggregated data only.

## Development Insights Ingest (Optional)
- **Internal endpoint**: `/api/internal/insights/*` (hidden, disabled by default).
- **Guardrails**:
  - `insights.ingest.enabled=false` by default.
  - `X-Insights-Key` required for every request.
- **CI wiring**:
  - `INSIGHTS_INGEST_BASE_URL` (GitHub variable)
  - `INSIGHTS_INGEST_KEY` (GitHub secret)
- **Behavior**: If those values are missing, CI steps skip ingestion without failing builds/releases.
- **Automatic tracking**:
  - PR validation emits events automatically (`PR_OPENED`, `PR_VALIDATION_PASSED`, `PR_VALIDATION_FAILED`).
  - Production release emits `PR_MERGED` and `PRODUCTION_VERIFIED` (or `PRODUCTION_RELEASE_FAILED` on failure).
  - No manual admin input is required for standard CI/CD flow tracking.
- **Initiative grouping (multi-PR business cycles)**:
  - Priority 1: PR label `initiative:<id>` or `insights:<id>` (explicit business initiative id).
  - Priority 2: Conventional PR title scope, e.g. `feat(cfp): ...` groups into `initiative-cfp`.
  - Priority 3: PR branch token.
  - Fallback: `pr-<number>`.
  This allows end-to-end tracking across several iterative PRs until production delivery of one business capability.
- **Failure signals**: CI/CD also emits failure events when available:
  - `PR_VALIDATION_FAILED`
  - `PRODUCTION_RELEASE_FAILED`
  This allows lead-time dashboards to include non-success outcomes.
- **Quality ratios** (admin insights status):
  - PR validation success rate (`passed / total`)
  - PR validation success rate (last 7d)
  - Production success rate (`production_verified / (production_verified + release_failed)`)
  - Production success rate (last 7d)
- **Short-term delivery trend** (admin insights status):
  - Events in last 24 hours
  - Events in previous 24 hours
  - Trend delta vs previous 24 hours
  - Active initiatives in last 24 hours
  - Events in last 7 days
  - Events in previous 7 days
  - Trend delta vs previous 7 days
  - Active initiatives in last 7 days
  - Events in last 30 days
  - Events in previous 30 days
  - Trend delta vs previous 30 days
  - Active initiatives in last 30 days
  - Top event types in last 7 days (top 5)
- **Freshness guardrail** (admin insights status):
  - Minutes since last event
  - Freshness status (`healthy`/`stale`) based on `insights.ledger.stale-minutes` (default 1440)
- **Aging open initiatives** (admin insights status):
  - Open initiatives older than 7 days
  - Open initiatives older than 30 days
  - Open initiatives stalled for more than 7 days (no events)
  - Open initiatives stalled for more than 30 days (no events)
- **CSV export**: Admin insights can be exported from `/api/private/admin/insights/initiatives/export.csv` (admin only).

## Tracked Events
- **Page Views**: `page_view:{route}`
- **Funnel Steps**: `funnel:{step}` (login, community, profile and economy steps)
- **CTA Clicks**: `cta:{releases|issues|kofi}:{yyyy-mm-dd}` for the Releases, Report Issue and Ko-Fi buttons.

Event, talk, stage and speaker counters were removed together with the events module (#1610).
Legacy keys may still exist in `metrics-v2.json`; they are kept but no longer reported.

## Dashboard Definitions
The dashboard at `/private/admin/metrics` shows:
- **CTA summary**: clicks per CTA and active days in the selected range.
- **Product funnel**: canonical funnel steps compared with successful logins.
- **Data quality**: discarded samples (dedupe, bot, burst, buffer full).
- **Maintenance and health**: metrics file schema/size and flush state.

## Navigation & Filters
- **Filters**: Date range (today, 7 days, 30 days, all). Persisted via URL query params.
- **Data Health**: Status indicators for "Outdated" or "No Data".
- **Exports**: CSV export of the daily CTA table at `/private/admin/metrics/export` (format `metrics-ctas-<range>-<timestamp>.csv`).

## Local Validation
1. Run `mvn quarkus:dev`.
2. Browse the site to generate events.
3. Check `quarkus-app/data/metrics-v2.json`.
4. View dashboard at `/private/admin`.
