package com.piashcse.service

import com.piashcse.plugin.appMicrometerRegistry
import io.micrometer.core.instrument.Counter

/** Application-level counters for the money, outbox and platform paths. */
object AppMetrics {
    private fun counter(
        name: String,
        description: String,
    ): Counter = Counter.builder(name).description(description).register(appMicrometerRegistry)

    val outboxDelivered: Counter = counter("app.outbox.delivered", "Outbox events delivered to subscribers")
    val outboxFailed: Counter = counter("app.outbox.failed", "Outbox delivery failures")
    val outboxDeadLettered: Counter = counter("app.outbox.dead_lettered", "Outbox rows retired to the dead-letter table")
    val paymentsCreated: Counter = counter("app.payment.created", "Payment intents created")
    val paymentsConfirmed: Counter = counter("app.payment.confirmed", "Payments confirmed/completed")
    val refundsCompleted: Counter = counter("app.refund.completed", "Refunds marked REFUNDED")
    val refundsRejected: Counter = counter("app.refund.rejected", "Refunds rejected")
    val payoutsRequested: Counter = counter("app.payout.requested", "Seller payout requests")
    val payoutsPaid: Counter = counter("app.payout.paid", "Payout rows marked PAID")
    val subscriptionsCreated: Counter = counter("app.subscription.created", "Subscriptions created")
    val digitalDownloads: Counter = counter("app.digital.download", "Digital downloads served")
    val subscriptionBillingSucceeded: Counter = counter("app.subscription.billing.succeeded", "Subscription invoices paid")
    val subscriptionBillingFailed: Counter = counter("app.subscription.billing.failed", "Subscription renewal failures")
    val retentionPurged: Counter = counter("app.retention.purged", "Rows deleted by the retention job")
    val retentionCleanupRuns: Counter = counter("app.retention.runs", "Completed retention cleanup runs")
    val retentionCleanupFailures: Counter = counter("app.retention.failures", "Failed retention cleanup runs")
    val supportTicketsOpened: Counter = counter("app.support.ticket.opened", "Support tickets opened")
    val b2bQuotesRequested: Counter = counter("app.b2b.quote.requested", "B2B quote requests")
    val paymentWebhooks: Counter = counter("app.payment.webhook", "Payment webhooks received")
    val carrierWebhooks: Counter = counter("app.carrier.webhook", "Carrier webhooks received")
    val cacheHits: Counter = counter("app.cache.hits", "Cache reads served from a backend")
    val cacheMisses: Counter = counter("app.cache.misses", "Cache reads that missed or could not be decoded")
    val cacheFallbacks: Counter = counter("app.cache.fallbacks", "Cache operations served by the local fallback after a Redis failure")
    val cacheErrors: Counter = counter("app.cache.errors", "Redis cache command failures")
    val cacheSerializationErrors: Counter =
        counter("app.cache.serialization.errors", "Values that could not be JSON-serialized for the cache")
    val rateLimitFallbacks: Counter = counter("app.rate_limit.fallbacks", "Rate limit checks that fell back to in-process limits")
    val workerTasksSucceeded: Counter = counter("app.worker.tasks.succeeded", "Background tasks completed successfully")
    val workerTasksFailed: Counter = counter("app.worker.tasks.failed", "Background tasks that failed")
    val workerLeadershipChanges: Counter = counter("app.worker.leadership.changes", "Worker leadership lock acquisitions/losses")
    val httpServerErrors: Counter = counter("app.http.errors.server", "Requests mapped to HTTP 5xx responses")
    val httpClientErrors: Counter = counter("app.http.errors.client", "Requests mapped to HTTP 4xx responses")
}
