# Transactional Outbox & Dead Letters

Transactional outbox, dead-letter inspection and replay.

## Customer-facing event types

`ORDER_PLACED`, `PAYMENT_COMPLETED`, `REFUND_STATUS_CHANGED`, `RMA_STATUS_CHANGED`,
`USER_REGISTERED`, `ADMIN_ACTION`, `SEND_EMAIL`.

## Admin endpoints

| Method | Endpoint | Description |
|---|---|---|
| <span class="method-badge get">GET</span> | `/api/v1/admin/outbox/summary` | Pending rows + dead-letter count |
| <span class="method-badge get">GET</span> | `/api/v1/admin/outbox/dead-letters` | Paginated dead letters |
| <span class="method-badge post">POST</span> | `/api/v1/admin/outbox/dead-letters/{id}/requeue` | Requeue a payload |
| <span class="method-badge post">POST</span> | `/api/v1/admin/outbox/dead-letters/requeue` | Bulk requeue dead letters |
| <span class="method-badge get">GET</span> | `/api/v1/admin/outbox/dead-letters/{id}` | Inspect a dead letter |

## Semantics

- `published_at` is set only after all subscribers succeed (at-least-once delivery).
- **Claim lease**: `claimed_at` stores the lease deadline. A poller claims a row for 5 minutes; if
  it crashes, another poller can reclaim the row after the lease expires.
- **Backoff and cap**: failed deliveries release the row into exponential backoff starting at 5
  seconds, doubling up to 30 minutes per attempt, capped at 100 attempts before the row is copied
  to `outbox_dead_letter` and retired (`published_at` set). `GET /api/v1/admin/outbox/summary`
  reports `stuckPending` (rows with at least 10 attempts) for alerting.
- **Subscriber idempotency**: outbox deliveries are acknowledged and retried with a stable event id
  (`outbox.id`). `EventBus` passes an `EventContext(eventId, attempt)` to the context-aware
  `Subscriber.onEvent(event, context)` overload (legacy `onEvent(event)` subscribers still work)
  and deduplicates successful deliveries per `(eventId, subscriber)` in-process. Subscribers that
  need cross-restart durability can implement `IdempotentSubscriber`
  (`isAlreadyProcessed`/`markProcessed`) and persist the dedup key supplied by
  `context.dedupKey(...)`.
- **Dead-letter requeue**: single and bulk requeues lock the dead-letter row in a transaction in
  deterministic id order; concurrent requeues cannot duplicate the copied outbox row.
- Poison rows are reported via metrics/logs; admin replay copies the payload back into the
  outbox and removes the dead letter.
- Notifications use templates and per-event channel preferences; email/SMS/push provider
  failures are retried and dead-lettered like any other subscriber.

See [Notifications](notification.md).
## Endpoint Details

### 1. Outbox summary

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/outbox/summary</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/outbox/summary' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "pending": 1,
  "deadLetters": 1,
  "oldestPendingAt": "2024-05-06T12:00:00",
  "stuckPending": 0
}
```

---

### 2. List dead letters

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/outbox/dead-letters</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/outbox/dead-letters?page=1&perPage=20' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "data": [
    {
      "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "eventType": "CUSTOMER",
      "aggregateType": "CUSTOMER",
      "aggregateId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
      "payload": "{}",
      "error": "None",
      "attempts": 1,
      "createdAt": "2024-05-06T12:00:00"
    }
  ],
  "metadata": {
    "totalCount": 1,
    "limit": 20,
    "offset": 0,
    "page": 1,
    "perPage": 20,
    "totalPages": 1,
    "hasNext": false,
    "hasPrev": false
  }
}
```

---

### 3. Requeue dead letter

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/outbox/dead-letters/{id}/requeue</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/outbox/dead-letters/6c5078d3-f8e3-4c88-9afe-48b5423c664f/requeue' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "message": "Operation completed"
}
```

---

### 4. Bulk requeue dead letters

<div class="endpoint-header">
  <span class="method-badge post">POST</span>
  <span class="endpoint-path">/api/v1/admin/outbox/dead-letters/requeue</span>
</div>

```bash
curl -X 'POST' \
  'http://localhost:8080/api/v1/admin/outbox/dead-letters/requeue' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "ids": [
    "6c5078d3-f8e3-4c88-9afe-48b5423c664f"
  ]
}'
```

#### Response

```json
{
  "message": "Operation completed"
}
```

---

### 5. Inspect a dead letter

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/outbox/dead-letters/{id}</span>
</div>

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/outbox/dead-letters/6c5078d3-f8e3-4c88-9afe-48b5423c664f' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "id": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "eventType": "CUSTOMER",
  "aggregateType": "CUSTOMER",
  "aggregateId": "6c5078d3-f8e3-4c88-9afe-48b5423c664f",
  "payload": "{}",
  "error": "None",
  "attempts": 1,
  "createdAt": "2024-05-06T12:00:00"
}
```

---
