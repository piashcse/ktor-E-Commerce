# Audit Log

Immutable audit trail for administrative actions, actors and outcomes.

## Integrity and attribution

- Each audit record stores a tamper-evidence chain (`prevHash`/`entryHash`, SHA-256 over the previous
  hash plus the canonical row fields) and optional `requestId` correlation when the additive
  integrity table is migrated.
- Admin mutations record outcome (`SUCCESS`/`FAILURE`), client IP (proxy-aware via `clientIp`) and
  user-agent; resource ids are extracted from route parameters and action/resource fields are
  length-clamped to the schema.
- KYC verify/reject/revoke/reverify and payout approve/reject/pay/mark-paid emit explicit audit
  events attributed to the acting admin; seller KYC submissions, payout requests, review replies and
  dispute messages/resolutions are attributed to the acting seller/customer/admin.
- Retried events are deduplicated by actor + action + resource + outcome + event timestamp, so a
  SUCCESS retry cannot be merged with a FAILURE. Audit enqueue failures are logged and propagated
  (never silently swallowed).

## Authentication

All Audit Log endpoints require `ADMIN` role.

### Audit Log Endpoints

| Method | Endpoint | Description | Authentication Required |
|--------|----------|-------------|------------------------|
| <span class="method-badge get">GET</span> | `/api/v1/admin/audit-logs` | List audit logs | Yes (Admin) |
| <span class="method-badge get">GET</span> | `/api/v1/admin/audit-logs/{id}` | Get audit log by ID | Yes (Admin) |

---

## Endpoint Details

### 1. List Audit Logs

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/audit-logs</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `actorId` | string | No | Filter by actor user ID |
| `action` | string | No | Filter by action type (e.g., `APPROVE_SHOP`, `DEACTIVATE_USER`) |
| `resourceType` | string | No | Filter by resource type (e.g., `shop`, `user`, `product`) |
| `resourceId` | string | No | Filter by specific resource ID |
| `outcome` | string | No | Filter by outcome (`SUCCESS`, `FAILURE`) |
| `limit` | int | No | Max results (default: 20, max: 100) |
| `offset` | int | No | Pagination offset |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/audit-logs?action=APPROVE_SHOP&limit=20&offset=0' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "data": [
    {
      "id": "uuid",
      "actorId": "user-uuid",
      "actorEmail": "admin@example.com",
      "actorRole": "admin",
      "action": "APPROVE_SHOP",
      "resourceType": "shop",
      "resourceId": "shop-uuid",
      "details": "Shop approved by admin",
      "ipAddress": "192.168.1.1",
      "userAgent": "Mozilla/5.0...",
      "outcome": "SUCCESS",
      "executedAt": "2024-07-07T10:30:00",
      "createdAt": "2024-07-07T10:30:00"
    }
  ],
  "metadata": {
    "totalCount": 150,
    "limit": 20,
    "offset": 0
  }
}
```

---

### 2. Get Audit Log by ID

<div class="endpoint-header">
  <span class="method-badge get">GET</span>
  <span class="endpoint-path">/api/v1/admin/audit-logs/{id}</span>
</div>

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `id` | string | Yes | Unique identifier of the audit log entry |

#### Request

```bash
curl -X 'GET' \
  'http://localhost:8080/api/v1/admin/audit-logs/audit-log-uuid-123' \
  -H 'Authorization: Bearer <admin_token>'
```

#### Response

```json
{
  "id": "uuid",
  "actorId": "user-uuid",
  "actorEmail": "admin@example.com",
  "actorRole": "admin",
  "action": "APPROVE_SHOP",
  "resourceType": "shop",
  "resourceId": "shop-uuid",
  "details": "Shop approved by admin",
  "ipAddress": "192.168.1.1",
  "userAgent": "Mozilla/5.0...",
  "outcome": "SUCCESS",
  "executedAt": "2024-07-07T10:30:00",
  "createdAt": "2024-07-07T10:30:00"
}
```

## Covered administrative actions

Recent flows now emit explicit audit entries in addition to the existing user/shop/payment/refund
coverage:

- B2B account approval/terms changes, invoice settlement and dunning runs
- Subscription plan create/update/deactivate, activation and billing runs
- Support ticket assignment/status/priority updates, admin replies and internal notes
- Payment confirmation and fraud-review release

Use the `action`, `resourceType` and `resourceId` filters to trace a specific workflow.

---

## Error Handling

| Status Code | Description |
|-------------|-------------|
| `400` | Bad Request |
| `401` | Unauthorized |
| `403` | Forbidden |
| `404` | Not Found |
