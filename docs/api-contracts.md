# API Contracts

## Versioning

All business endpoints are under `/api/v1`. Health and metrics endpoints are unversioned (`/health*`, `/metrics`). Breaking changes require a new version prefix; additive fields and new optional query parameters do not.

The generated OpenAPI document is the machine-readable contract; it is generated at runtime from the route tree and served at `/swagger/documentation.yaml` (no committed static YAML file). Use `/swagger` for interactive exploration.

## Success responses

- `200 OK` with the resource or list payload.
- `201 Created` with the created resource where applicable.
- Actions without a resource return `200 OK` with `{ "message": "..." }`.
- `204 No Content` is not currently used.

Lists use the pagination envelope `{ "data": [...], "metadata": { ... } }` for endpoints that return paginated results; single resources are returned directly.

## Errors

Every failure uses the `ApiError` shape (`message`, `code`, optional `errors`/`requestId`, plus RFC 9457 aliases). See [Error Handling](errors.md) for the schema and status mapping. Validation and business-rule failures both use `400`; there is no `422` mapping. Unexpected server failures use `500` with `code: "INTERNAL"`.

## Idempotency

Mutating endpoints that can be retried safely accept an `Idempotency-Key` header:

- order placement/checkout (including guest checkout)
- payment intent creation
- seller payout requests
- POS sales and shipment label purchase
- shipping label creation (body `idempotencyKey` fallback)

Reuse the same key when retrying the same logical operation. A different payload with the same key is a client error. Keys are scoped per user/shop where the endpoint is scoped; header values are capped (checkout/order keys at 60 characters, payment/payout keys at 100). Refund, RMA and B2B endpoints do not currently honor `Idempotency-Key` and rely on their state-transition guards instead.

## Authentication

- `Authorization: Bearer <jwt>` for user, seller and admin endpoints.
- Scoped API keys use the same bearer scheme: `Authorization: Bearer <apiKey>` (not `X-API-Key`) and are scope-checked like roles.
- Webhooks are public but verified with the provider signature header (`Stripe-Signature`, `X-Webhook-Signature`, `X-Carrier-Signature`).

## Pagination and filtering

- When `page`/`perPage` are present they take precedence; otherwise `limit`/`offset` are used. Both parameter families are supported on paginated endpoints.
- Malformed (non-numeric) pagination values return `400`; numeric values outside safe bounds are clamped (`perPage`/`limit` to 1..100, `page` to >= 1, offset to <= 10000).
- Response metadata includes total count, current page/perPage and hasNext/hasPrev where supported.
- Unknown query parameters are ignored.

## Event catalog

Durable outbox event types (stable strings; do not rename without a migration/version):

| Aggregate | Event types |
|---|---|
| Orders | `ORDER_PLACED`, `ORDER_STATUS_CHANGED` |
| Payments/refunds | `PAYMENT_COMPLETED`, `REFUND_STATUS_CHANGED` |
| Returns | `RMA_STATUS_CHANGED` |
| Catalog | `BACK_IN_STOCK`, `LOW_STOCK` |
| Reviews | `SELLER_REVIEW_CREATED`, `PRODUCT_REVIEW_CREATED`, `REVIEW_REPLY` |
| Identity | `USER_REGISTERED`, `KYC_STATUS_CHANGED` |
| Sellers | `SHOP_STATUS_CHANGED`, `PAYOUT_STATUS_CHANGED`, `DISPUTE_CREATED` |
| Platform | `ADMIN_ACTION`, `SEND_EMAIL` |

Consumers must be idempotent: the outbox is at-least-once and an event can be replayed from dead letters.
