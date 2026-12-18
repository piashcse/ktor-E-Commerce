package com.piashcse.service

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.slf4j.LoggerFactory

sealed class BackgroundTask {
    data class ProcessImage(
        val filePath: String,
    ) : BackgroundTask()
}

/**
 * In-process image/background task queue. Runs on every replica (uploads are
 * instance-local) and drains queued work on stop instead of discarding it.
 */
object AsyncWorker {
    private val log = LoggerFactory.getLogger(AsyncWorker::class.java)
    private const val QUEUE_CAPACITY = 1_000
    private const val SHUTDOWN_GRACE_MS = 30_000L
    private val lock = Any()
    private var tasks = Channel<BackgroundTask>(QUEUE_CAPACITY)
    private var job: Job? = null

    @Volatile
    private var running = false

    fun start(scope: CoroutineScope) {
        synchronized(lock) {
            if (job?.isActive == true) return
            if (tasks.isClosedForSend) tasks = Channel(QUEUE_CAPACITY)
            running = true
            job =
                scope.launch(Dispatchers.IO) {
                    try {
                        for (task in tasks) {
                            try {
                                when (task) {
                                    is BackgroundTask.ProcessImage -> ImageCompressor.compress(task.filePath)
                                }
                                AppMetrics.workerTasksSucceeded.increment()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                AppMetrics.workerTasksFailed.increment()
                                log.error("Failed to process ${task::class.simpleName}", e)
                            }
                        }
                    } finally {
                        running = false
                    }
                }
        }
    }

    fun isRunning(): Boolean = running

    fun enqueue(task: BackgroundTask): Boolean {
        synchronized(lock) {
            if (job?.isActive != true || tasks.isClosedForSend) {
                log.warn("AsyncWorker is stopped; dropping ${task::class.simpleName}")
                return false
            }
            val result = tasks.trySend(task)
            if (result.isFailure) {
                AppMetrics.workerTasksFailed.increment()
                log.warn("AsyncWorker queue is full or stopped; dropping ${task::class.simpleName}")
            }
            return result.isSuccess
        }
    }

    /**
     * Closes the queue to new work, then lets the consumer drain already queued
     * tasks (bounded by [gracePeriodMs] to keep shutdown responsive).
     */
    fun stop(gracePeriodMs: Long = SHUTDOWN_GRACE_MS) {
        val jobToStop = synchronized(lock) { job } ?: return
        synchronized(lock) {
            running = false
            tasks.close()
        }
        val drained =
            runBlocking {
                withTimeoutOrNull(gracePeriodMs) {
                    jobToStop.join()
                    true
                } ?: false
            }
        if (!drained) {
            log.warn("AsyncWorker shutdown grace period elapsed; cancelling remaining jobs")
            jobToStop.cancel()
        }
        synchronized(lock) {
            if (job === jobToStop) job = null
        }
    }
}
