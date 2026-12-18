# Operations Guide

## Probes and observability

| Endpoint | Purpose | Response |
|---|---|---|
| `GET /health` | Process/version summary | `{"status":"UP","version":"..."}` |
| `GET /health/live` | Liveness | `{"message":"UP"}` |
| `GET /health/ready` | Bounded primary + replica probes, Redis cache and worker status | `200` `{"message":"READY","checks":{...}}` or `503` `ApiError` |
| `GET /metrics` | Prometheus scrape | Plain text |

`/metrics` is intentionally internal:

- If `METRICS_TOKEN` is set, callers must send `X-Metrics-Token`.
- If it is empty, only loopback requests are allowed and only when `TRUST_PROXY=false` and `FORCE_HTTPS=false`.
- In production (behind a proxy/TLS), always set `METRICS_TOKEN`.

Standard JVM/HTTP metrics are registered through Micrometer, plus application counters:

- outbox: `app_outbox_delivered_total`, `app_outbox_failed_total`, `app_outbox_dead_lettered_total`
- cache/rate limits: `app_cache_hits_total`, `app_cache_misses_total`, `app_cache_fallbacks_total`, `app_cache_errors_total`, `app_cache_serialization_errors_total`, `app_rate_limit_fallbacks_total`
- workers/retention: `app_worker_tasks_succeeded_total`, `app_worker_tasks_failed_total`, `app_worker_leadership_changes_total`, `app_retention_runs_total`, `app_retention_failures_total`, `app_retention_purged_total`
- HTTP: `app_http_errors_client_total`, `app_http_errors_server_total`
- commerce: payments, refunds, payouts, subscriptions, digital downloads, webhooks, support/B2B counters

Email delivery successes/failures are handled through the SMTP subscriber; failures surface in the outbox failure/dead-letter counters rather than a separate email counter. Logs include `[req=<id>]` via coroutine-propagated MDC; the same ID is returned as `X-Request-Id`. ANSI log colors are disabled when `APP_ENV=production`.

## Configuration

Configuration is loaded from the environment (`.env` locally). `.env.example` is the canonical list. The most important groups:

### Core

| Variable | Default | Notes |
|---|---|---|
| `PORT` / `HOST` | `8080` / `localhost` | HTTP bind |
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USER` / `DB_PASSWORD` | localhost / 5432 / ktor-ecommerce / postgres / postgres | Primary database |
| `DB_READ_URL` | unset | Optional read replica; readiness checks it |
| `DB_POOL_SIZE` / `DB_MIN_IDLE` / `DB_CONNECTION_TIMEOUT_MS` | `10` / `2` / `30000` | Hikari primary pool (validated) |
| `DB_STATEMENT_TIMEOUT_MS` / `DB_LOCK_TIMEOUT_MS` / `DB_IDLE_TX_TIMEOUT_MS` | `30000` / `5000` / `60000` | PostgreSQL per-connection timeouts |
| `DB_LEADERSHIP_POOL_SIZE` | `8` | Dedicated pool for pinned worker leadership locks |
| `MAX_JSON_BODY_BYTES` / `MAX_MULTIPART_BODY_BYTES` / `MAX_FORM_FIELD_BYTES` | `1048576` / `8388608` / `65536` | Request body caps; oversized requests return `413` |
| `APP_ENV` | `development` | One of `development`, `test`, `staging`, `production` |
| `JWT_SECRET` | — | Required nonblank; generate with `openssl rand -base64 48` |
| `MFA_ENCRYPTION_KEY` / `DIGITAL_URL_SECRET` | unset | Required in production; derived from `JWT_SECRET` with a warning in dev |
| `ALLOWED_ORIGINS` | local origins | Comma-separated absolute http(s) origins or `*` |
| `FORCE_HTTPS` | `false` | Emit HSTS only behind TLS termination |
| `TRUST_PROXY` | `false` | Trust `X-Forwarded-*`; enable only behind a sanitizing proxy |
| `REDIS_URL` | unset | Optional `redis://`/`rediss://` cache and shared rate limiter; falls back to in-process state and metrics if unreachable |

### Providers

| Variable | Notes |
|---|---|
| `PAYMENT_PROVIDER` | `manual` (COD and bank transfer) or `stripe` |
| `STRIPE_SECRET_KEY`, `STRIPE_WEBHOOK_SECRET` | Required when Stripe is enabled |
| `SHIPPING_PROVIDER` | `manual` or `shippo` |
| `SHIPPO_API_TOKEN`, `CARRIER_WEBHOOK_SECRET` | Required when Shippo is enabled |
| `UPLOAD_DIR` | Local upload root (default `uploads`) |
| `EMAIL_HOST`, `EMAIL_PORT`, `EMAIL_USERNAME`, `EMAIL_PASSWORD`, `EMAIL_SSL` | SMTP delivery |

### Limits and storefront

| Variable | Notes |
|---|---|
| `RATE_LIMIT_*` | `limit:refillMinutes` per scope (auth, OTP, refresh, write, search, seller/admin write, general); malformed/zero values fail startup |
| `FX_MAX_AGE_HOURS` | Reject stale FX rates; `0` disables |
| `FREE_SHIPPING_THRESHOLD` | Storefront shipping rule |
| `RETURN_WINDOW_DAYS` | Refund/RMA window |
| `REQUIRE_POLICY_CONSENT` | Require all policies accepted before checkout |
| `PUBLIC_BASE_URL`, `STOREFRONT_URL` | Links in emails and responses |

## Deployment

A `Dockerfile` and `docker-compose.yml` are provided.

1. Build: `docker build -t ktor-ecom .`
2. Provide secrets via environment/secret manager, not a baked `.env`.
3. Point the container at PostgreSQL and run with a non-root user.
4. Set `METRICS_TOKEN`, `FORCE_HTTPS=true` and `TRUST_PROXY=true` when behind TLS/proxy.
5. Mount `UPLOAD_DIR` on persistent storage, or replace local uploads with object storage before scaling horizontally.
6. Probes: `/health/live` for liveness, `/health/ready` for readiness (returns checks for database, optional replica, Redis cache mode/health and worker leadership; sends compact `X-Readiness-*` headers).
7. `docker-compose.yml` passes all supported `.env.example` variables through to the app container; keep `.env` out of images and inject secrets at deploy time.
8. Startup validates `APP_ENV`, required secrets, provider allowlists, URLs, pool/timeout bounds, body limits and rate-limit strings before accepting traffic.

## Background work

| Worker | Responsibility |
|---|---|
| `OutboxPoller` | Claims outbox rows with a 5-minute lease, publishes to `EventBus` with per-(event, subscriber) dedup context, retries with exponential backoff (5s→30min), dead-letters after 100 attempts |
| `AsyncWorker` | Image processing and other queued background tasks |
| `StockReservationCleanup` | Releases expired reservations |
| `MaintenanceCleanup` | Retention cleanup for old operational rows |
| `SubscriptionBillingWorker` | Renewals, dunning and invoice generation |

Each background worker acquires a Postgres advisory lock at startup, so only one replica runs the outbox poller, billing loop or cleanup jobs. Set `REDIS_URL` to share the cache and rate limits. The `EventBus` remains in-process, so outbox events are handled by the poller leader; if the leader exits, restart/redeploy to re-elect (runtime re-election is not implemented).

## Runbook

### Outbox backlog or dead letters

1. `GET /api/v1/admin/outbox/summary` — check pending and dead-letter counts.
2. `GET /api/v1/admin/outbox/dead-letters` — inspect the error and payload.
3. Fix the cause (provider down, malformed payload, subscriber bug).
4. `POST /api/v1/admin/outbox/dead-letters/{id}/requeue` (or bulk requeue).
5. Watch the pending count return to zero.

### Payment webhook failures

Provider webhooks return `500` with an `ApiError` so the provider retries. Repeated `500`s usually mean:

- the payment/refund/order row is not visible yet (ordering issue; refund webhooks referencing an unknown provider refund id stay `RECEIVED` and retryable),
- a late/duplicate capture auto-refund failed at the provider, or
- signature verification/config is wrong (`STRIPE_WEBHOOK_SECRET`; invalid signatures return `400`, not `500`).

Amount/currency mismatches are stored as `FAILED` webhook rows and flag the payment for risk review instead of retrying forever.
`POST /api/v1/admin/payments/reconcile` repairs local paid-order/refund drift; webhook replay uses the same live processor and is audited via the transactional outbox.

Confirm the provider secret and re-send the event from the provider dashboard after the local row exists.

### Stale FX rates

If checkout rejects quotes, check `/api/v1/fx-rates` and the last `fx_rate` update. Either refresh rates or raise `FX_MAX_AGE_HOURS` temporarily. Do not disable staleness in production without a documented decision.

### Failed payouts

Seller payouts are captured by `PayoutLedger`. Check `GET /api/v1/admin/payouts` for `FAILED` rows, inspect the provider reference, then retry the payout action. Ledger writes are idempotent per order.

### Read replica down

`/health/ready` returns `503` when the replica is unreachable. Remove `DB_READ_URL` and restart to fall back to the primary, or restore replica connectivity. Do not let readiness stay green with a broken replica.

## Migrations and backup/restore

- Flyway runs on startup with `validateOnMigrate=true`; applied migrations are immutable and out-of-order runs fail fast.
- Use expand/contract migrations: add nullable/backfilled columns first, deploy code, then tighten constraints in a later release. Set conservative `DB_STATEMENT_TIMEOUT_MS`/`DB_LOCK_TIMEOUT_MS` for migration safety on busy tables.
- Take a verified backup before upgrades and rehearse the upgrade path in CI (`MigrationUpgradeIntegrationTest` applies V1 then migrates to latest).
- Back up PostgreSQL with `pg_dump`/PITR; the database is the source of truth.
- `UPLOAD_DIR` needs a matching filesystem backup.
- Outbox/dead-letter rows are part of the database backup; replaying after a restore may re-deliver events, so subscribers must remain idempotent.
- Test restores regularly; a backup that has never been restored is not verified.
- Secrets (`JWT_SECRET`, `MFA_ENCRYPTION_KEY`, `DIGITAL_URL_SECRET`, provider keys) should be rotated through the deployment secret store; rotating `JWT_SECRET` invalidates existing sessions, while `MFA_ENCRYPTION_KEY` changes require re-encrypting TOTP secrets first.
