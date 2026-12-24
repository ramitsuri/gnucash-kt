package com.ramitsuri.gnucashreports.reports

import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.model.report.MonthYear
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlinx.datetime.Month

@OptIn(ExperimentalCoroutinesApi::class)
class ReportRegeneratorTest {

    private val dummyConfig = Config(
        file = "input/v1.0.gnucash",
        assetsRootAccount = "Assets",
        expenseRootAccount = "Expenses",
        incomeRootAccount = "Income",
        liabilitiesRootAccount = "Liabilities",
        recentTransactionsOnly = false,
        reports = emptyList(),
        txGroupConfig = Config.TxGroupConfig(30, emptyList()),
        accountBalances = emptyList(),
    )

    @Test
    fun testThreeRapidMarkDirtyRunsExactlyOnceAfterDebounce() = runTest {
        var callCount = 0
        var lastSinceOverride: MonthYear? = null
        var lastFullRegen = false

        val regenerator = ReportRegenerator(
            config = dummyConfig,
            scope = this,
            debounceMs = 1000L,
            clock = Clock.System,
            onGenerate = { _, sinceOverride, fullRegen ->
                callCount++
                lastSinceOverride = sinceOverride
                lastFullRegen = fullRegen
            },
        )

        regenerator.markDirty(MonthYear(month = Month.OCTOBER, year = 2026))
        regenerator.markDirty(MonthYear(month = Month.NOVEMBER, year = 2026))
        regenerator.markDirty(MonthYear(month = Month.DECEMBER, year = 2026))

        assertEquals(0, callCount)
        assertTrue(regenerator.isDirty())

        advanceTimeBy(500)
        assertEquals(0, callCount)

        advanceTimeBy(600)
        assertEquals(1, callCount)
        assertEquals(MonthYear(month = Month.OCTOBER, year = 2026), lastSinceOverride)
        assertFalse(lastFullRegen)
        assertFalse(regenerator.isDirty())
    }

    @Test
    fun testMarkDirtyEarlierDateTakesPrecedence() = runTest {
        var capturedSinceOverride: MonthYear? = null

        val regenerator = ReportRegenerator(
            config = dummyConfig,
            scope = this,
            debounceMs = 1000L,
            clock = Clock.System,
            onGenerate = { _, sinceOverride, _ ->
                capturedSinceOverride = sinceOverride
            },
        )

        regenerator.markDirty(MonthYear(month = Month.DECEMBER, year = 2026))
        regenerator.markDirty(MonthYear(month = Month.MARCH, year = 2024))

        advanceTimeBy(1050)
        assertEquals(MonthYear(month = Month.MARCH, year = 2024), capturedSinceOverride)
    }

    @Test
    fun testMarkFullRegenPassesFullRegenTrue() = runTest {
        var capturedFullRegen = false

        val regenerator = ReportRegenerator(
            config = dummyConfig,
            scope = this,
            debounceMs = 1000L,
            clock = Clock.System,
            onGenerate = { _, _, fullRegen ->
                capturedFullRegen = fullRegen
            },
        )

        regenerator.markFullRegen()
        advanceTimeBy(1050)

        assertTrue(capturedFullRegen)
        assertFalse(regenerator.isDirty())
    }

    @Test
    fun testFailedRegenKeepsDirtyStateForRetry() = runTest {
        var attempts = 0

        val regenerator = ReportRegenerator(
            config = dummyConfig,
            scope = this,
            debounceMs = 1000L,
            clock = Clock.System,
            onGenerate = { _, _, _ ->
                attempts++
                if (attempts == 1) {
                    throw RuntimeException("Database error during regen")
                }
            },
        )

        regenerator.markDirty(MonthYear(month = Month.JANUARY, year = 2026))
        advanceTimeBy(1050)

        assertEquals(1, attempts)
        assertTrue(regenerator.isDirty())
        assertEquals(MonthYear(month = Month.JANUARY, year = 2026), regenerator.getDirtyFrom())

        regenerator.runNow()
        assertEquals(2, attempts)
        assertFalse(regenerator.isDirty())
    }

    @Test
    fun testDirectRunNowThrowsAndRestoresDirtyState() = runTest {
        val regenerator = ReportRegenerator(
            config = dummyConfig,
            scope = this,
            debounceMs = 1000L,
            clock = Clock.System,
            onGenerate = { _, _, _ ->
                throw RuntimeException("Database error during regen")
            },
        )

        regenerator.markDirty(MonthYear(month = Month.JANUARY, year = 2026))

        assertFailsWith<RuntimeException> {
            regenerator.runNow()
        }

        assertTrue(regenerator.isDirty())
        assertEquals(MonthYear(month = Month.JANUARY, year = 2026), regenerator.getDirtyFrom())
    }

    @Test
    fun testDefaultDebounceIs30Seconds() = runTest {
        var callCount = 0

        val regenerator = ReportRegenerator(
            config = dummyConfig,
            scope = this,
            clock = Clock.System,
            onGenerate = { _, _, _ ->
                callCount++
            },
        )

        regenerator.markDirty(MonthYear(month = Month.DECEMBER, year = 2026))
        advanceTimeBy(29_000)
        assertEquals(0, callCount)

        advanceTimeBy(1_500)
        assertEquals(1, callCount)
        assertFalse(regenerator.isDirty())
    }
}
