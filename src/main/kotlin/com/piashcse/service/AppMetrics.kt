package com.piashcse.service

import com.piashcse.plugin.appMicrometerRegistry
import io.micrometer.core.instrument.Counter

/** Application-level counters for the money, outbox and platform paths. */
object AppMetrics {
    val outboxDelivered: Counter =
        Counter.builder("app.outbox.delivered").description("Outbox events delivered to subscribers").register(appMicrometerRegistry)
    val outboxFailed: Counter =
        Counter.builder("app.outbox.failed").description("Outbox delivery failures").register(appMicrometerRegistry)
    val outboxDeadLettered: Counter =
        Counter.builder(
            "app.outbox.dead_lettered",
        ).description("Outbox rows retired to the dead-letter table").register(appMicrometerRegistry)
    val paymentsCreated: Counter =
        Counter.builder("app.payment.created").description("Payment intents created").register(appMicrometerRegistry)
    val paymentsConfirmed: Counter =
        Counter.builder("app.payment.confirmed").description("Payments confirmed/completed").register(appMicrometerRegistry)
    val refundsCompleted: Counter =
        Counter.builder("app.refund.completed").description("Refunds marked REFUNDED").register(appMicrometerRegistry)
    val refundsRejected: Counter =
        Counter.builder("app.refund.rejected").description("Refunds rejected").register(appMicrometerRegistry)
    val payoutsRequested: Counter =
        Counter.builder("app.payout.requested").description("Seller payout requests").register(appMicrometerRegistry)
    val payoutsPaid: Counter =
        Counter.builder("app.payout.paid").description("Payout rows marked PAID").register(appMicrometerRegistry)
    val subscriptionsCreated: Counter =
        Counter.builder("app.subscription.created").description("Subscriptions created").register(appMicrometerRegistry)
    val digitalDownloads: Counter =
        Counter.builder("app.digital.download").description("Digital downloads served").register(appMicrometerRegistry)
    val subscriptionBillingSucceeded: Counter =
        Counter.builder("app.subscription.billing.succeeded").description("Subscription invoices paid").register(appMicrometerRegistry)
    val subscriptionBillingFailed: Counter =
        Counter.builder("app.subscription.billing.failed").description("Subscription renewal failures").register(appMicrometerRegistry)
    val retentionPurged: Counter =
        Counter.builder("app.retention.purged").description("Rows deleted by the retention job").register(appMicrometerRegistry)
    val retentionCleanupRuns: Counter =
        Counter.builder("app.retention.runs").description("Completed retention cleanup runs").register(appMicrometerRegistry)
    val retentionCleanupFailures: Counter =
        Counter.builder("app.retention.failures").description("Failed retention cleanup runs").register(appMicrometerRegistry)
    val supportTicketsOpened: Counter =
        Counter.builder("app.support.ticket.opened").description("Support tickets opened").register(appMicrometerRegistry)
    val b2bQuotesRequested: Counter =
        Counter.builder("app.b2b.quote.requested").description("B2B quote requests").register(appMicrometerRegistry)
    val paymentWebhooks: Counter =
        Counter.builder("app.payment.webhook").description("Payment webhooks received").register(appMicrometerRegistry)
    val carrierWebhooks: Counter =
        Counter.builder("app.carrier.webhook").description("Carrier webhooks received").register(appMicrometerRegistry)
    val cacheHits: Counter =
        Counter.builder("app.cache.hits").description("Cache reads served from a backend").register(appMicrometerRegistry)
    val cacheMisses: Counter =
        Counter.builder("app.cache.misses").description("Cache reads that missed or could not be decoded").register(appMicrometerRegistry)
    val cacheFallbacks: Counter =
        Counter.builder(
            "app.cache.fallbacks",
        ).description("Cache operations served by the local fallback after a Redis failure").register(appMicrometerRegistry)
    val cacheErrors: Counter =
        Counter.builder("app.cache.errors").description("Redis cache command failures").register(appMicrometerRegistry)
    val cacheSerializationErrors: Counter =
        Counter.builder(
            "app.cache.serialization.errors",
        ).description("Values that could not be JSON-serialized for the cache").register(appMicrometerRegistry)
    val rateLimitFallbacks: Counter =
        Counter.builder(
            "app.rate_limit.fallbacks",
        ).description("Rate limit checks that fell back to in-process limits").register(appMicrometerRegistry)
    val workerTasksSucceeded: Counter =
        Counter.builder("app.worker.tasks.succeeded").description("Background tasks completed successfully").register(appMicrometerRegistry)
    val workerTasksFailed: Counter =
        Counter.builder("app.worker.tasks.failed").description("Background tasks that failed").register(appMicrometerRegistry)
    val workerLeadershipChanges: Counter =
        Counter.builder(
            "app.worker.leadership.changes",
        ).description("Worker leadership lock acquisitions/losses").register(appMicrometerRegistry)
    val httpServerErrors: Counter =
        Counter.builder("app.http.errors.server").description("Requests mapped to HTTP 5xx responses").register(appMicrometerRegistry)
    val httpClientErrors: Counter =
        Counter.builder("app.http.errors.client").description("Requests mapped to HTTP 4xx responses").register(appMicrometerRegistry)
}
