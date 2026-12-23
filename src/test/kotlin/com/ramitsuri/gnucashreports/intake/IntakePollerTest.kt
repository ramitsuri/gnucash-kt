package com.ramitsuri.gnucashreports.intake

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class IntakePollerTest {

    private lateinit var dbFile: File
    private lateinit var store: StagingInboxStore

    @BeforeTest
    fun setUp() {
        dbFile = File.createTempFile("staging_inbox_poller_test_", ".sqlite")
        store = StagingInboxStore(dbFile.absolutePath)
    }

    @AfterTest
    fun tearDown() {
        dbFile.delete()
    }

    private class CountingRelayClient : FirestoreRelayClient {
        var callCount = 0
        override suspend fun listIncomingEmails(): List<FirestoreEmailDocument> {
            callCount++
            return emptyList()
        }

        override suspend fun deleteDocument(documentName: String) {}
    }

    @Test
    fun `start does not run when intake is disabled`() = runTest {
        val config = EmailIntakeConfig(enabled = false)
        val relayClient = CountingRelayClient()
        val service = EmailIntakeService(config, store, relayClient)

        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val poller = IntakePoller(service, initialDelayMs = 100L)
        val job = poller.start(testScope)

        testScheduler.advanceTimeBy(1000L)
        assertEquals(0, relayClient.callCount)
        assertTrue(job.isCompleted)
        testScope.cancel()
    }

    @Test
    fun `start runs periodic polls when intake is enabled`() = runTest {
        val config = EmailIntakeConfig(enabled = true, pollIntervalSeconds = 60)
        val relayClient = CountingRelayClient()
        val service = EmailIntakeService(config, store, relayClient)

        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val poller = IntakePoller(service, initialDelayMs = 100L)
        val job = poller.start(testScope)

        // Before initial delay -> 0 calls
        assertEquals(0, relayClient.callCount)

        // Advance past initial delay (100ms)
        testScheduler.advanceTimeBy(150L)
        assertEquals(1, relayClient.callCount)

        // Advance by 60 seconds -> 2nd poll
        testScheduler.advanceTimeBy(60_000L)
        assertEquals(2, relayClient.callCount)

        job.cancel()
        testScope.cancel()
    }
}
