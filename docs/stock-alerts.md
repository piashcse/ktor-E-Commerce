# Stock Alerts

Customer back-in-stock subscriptions for products and variants.

## Endpoints

| Method | Endpoint | Description |
|---|---|---|
| <span class="method-badge get">GET</span> | `/api/v1/stock-alerts` | List your active/notified alerts |
| <span class="method-badge post">POST</span> | `/api/v1/stock-alerts` | Subscribe to a product or variant alert |
| <span class="method-badge delete">DELETE</span> | `/api/v1/stock-alerts/{productId}` | Remove all alerts for a product |
| <span class="method-badge delete">DELETE</span> | `/api/v1/stock-alerts/{productId}?variantId={variantId}` | Remove one variant/product-level alert |

Subscribe body:

```json
{
  "productId": "product-uuid",
  "variantId": "variant-uuid"
}
```

- `variantId` is optional; omitted/null subscribes to product-level restocks.
- A customer may hold one subscription per `(product, variant)` combination.
- Deleting without `variantId` keeps the legacy behaviour and removes every
  alert for the product. Passing `variantId` removes only that variant alert;
  passing `variantId=` (empty) targets the product-level alert.
- Subscriptions require an active, non-deleted product; variants must belong to
  the product.
- Notifications are dispatched from the outbox `BACK_IN_STOCK` event. The event
  is emitted centrally whenever a stock mutation moves a warehouse row from
  `<= 0` to `> 0`, including adjustments, order cancellations, refunds and RMA
  replacements. Restores to an inactive warehouse do not notify customers
  because that stock is not sellable.
- Once notified, `notifiedAt` is set and the alert is not sent again until the
  customer resubscribes.
