package com.ramitsuri.gnucashreports.reports

import com.ramitsuri.gnucashreports.generateReports
import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.model.report.MonthYear
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant

typealias ReportGeneratorFn = (
    config: Config,
    sinceOverride: MonthYear?,
    fullRegen: Boolean,
) -> Unit

class ReportRegenerator(
    private val config: Config,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 60_000L,
    private val clock: Clock = Clock.System,
    private val onGenerate: ReportGeneratorFn = ::generateReports,
) {
    private val stateMutex = Mutex()
    private val runMutex = Mutex()

    private var dirtyFrom: MonthYear? = null
    private var fullRegen: Boolean = false
    private var lastRegenAt: Instant? = null
    private var pendingJob: Job? = null

    suspend fun markDirty(monthYear: MonthYear) {
        stateMutex.withLock {
            dirtyFrom = if (dirtyFrom == null) {
                monthYear
            } else {
                minOf(dirtyFrom!!, monthYear)
            }
            pendingJob?.cancel()
            pendingJob = scope.launch {
                delay(debounceMs)
                try {
                    runNow()
                } catch (_: Exception) {
                }
            }
        }
    }

    suspend fun markFullRegen() {
        stateMutex.withLock {
            fullRegen = true
            pendingJob?.cancel()
            pendingJob = scope.launch {
                delay(debounceMs)
                try {
                    runNow()
                } catch (_: Exception) {
                }
            }
        }
    }

    suspend fun runNow(force: Boolean = false) {
        val snapshotDirtyFrom: MonthYear?
        val snapshotFullRegen: Boolean

        stateMutex.withLock {
            pendingJob?.cancel()
            pendingJob = null
            if (!force && dirtyFrom == null && !fullRegen) {
                return
            }
            snapshotDirtyFrom = dirtyFrom
            snapshotFullRegen = fullRegen
            dirtyFrom = null
            fullRegen = false
        }

        runMutex.withLock {
            try {
                onGenerate(config, snapshotDirtyFrom, snapshotFullRegen)
                stateMutex.withLock {
                    lastRegenAt = clock.now()
                }
            } catch (e: Exception) {
                stateMutex.withLock {
                    dirtyFrom = when {
                        dirtyFrom == null -> snapshotDirtyFrom
                        snapshotDirtyFrom == null -> dirtyFrom
                        else -> minOf(dirtyFrom!!, snapshotDirtyFrom)
                    }
                    fullRegen = fullRegen || snapshotFullRegen
                }
                System.err.println("Error during report regeneration: ${e.message}")
                throw e
            }
        }
    }

    suspend fun isDirty(): Boolean = stateMutex.withLock { dirtyFrom != null || fullRegen }
    suspend fun getDirtyFrom(): MonthYear? = stateMutex.withLock { dirtyFrom }
    suspend fun isFullRegen(): Boolean = stateMutex.withLock { fullRegen }
    suspend fun getLastRegenAt(): Instant? = stateMutex.withLock { lastRegenAt }
}
