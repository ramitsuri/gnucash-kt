@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

class IntakePoller(
    private val service: EmailIntakeService,
    private val initialDelayMs: Long = 10_000L,
) {
    private val logger = LoggerFactory.getLogger(IntakePoller::class.java)

    fun start(scope: CoroutineScope): Job {
        if (!service.config.enabled) {
            logger.info("Email intake is disabled; background poller will not start.")
            return Job().apply { complete() }
        }

        val interval = service.config.pollIntervalSeconds
        logger.info("Starting background email intake poller (interval=${interval}s)...")
        return scope.launch {
            delay(initialDelayMs)
            while (isActive) {
                try {
                    val res = service.syncOnce(IntakeTrigger.SCHEDULED)
                    val msg = "Scheduled sync finished: fetched=${res.fetched}, inserted=${res.inserted}, skipped=${res.duplicatesSkipped}, deleted=${res.deletedFromRelay}, error=${res.errorMessage}"
                    logger.info(msg)
                } catch (e: Exception) {
                    logger.error("Error during background email intake poll: ${e.message}", e)
                }
                delay(interval * 1000L)
            }
        }
    }
}
