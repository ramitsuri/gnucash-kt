package com.ramitsuri.gnucashreports.ledger

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TransactionSyncStoreTest {

    private lateinit var tempFile: File

    @BeforeTest
    fun setUp() {
        tempFile = File.createTempFile("test_tx_sync_store_", ".sqlite")
    }

    @AfterTest
    fun tearDown() {
        if (tempFile.exists()) {
            tempFile.delete()
        }
    }

    @Test
    fun testInitialStateHasEpochAndSeqZero() {
        val store = TransactionSyncStore(tempFile.absolutePath)
        val state = store.currentState()

        assertTrue(state.epoch.isNotBlank())
        assertEquals(0L, state.latestSeq)
    }

    @Test
    fun testRecordChangesEmptyIsNoOp() {
        val store = TransactionSyncStore(tempFile.absolutePath)
        val initial = store.currentState()

        store.recordChanges(emptyList(), emptyList())
        val after = store.currentState()

        assertEquals(initial.epoch, after.epoch)
        assertEquals(initial.latestSeq, after.latestSeq)
    }

    @Test
    fun testRecordChangesIncrementsSeqAndStoresState() {
        val store = TransactionSyncStore(tempFile.absolutePath)
        val initial = store.currentState()

        val tx1 = "00000000000000000000000000000001"
        val tx2 = "00000000000000000000000000000002"

        store.recordChanges(listOf(tx1, tx2), emptyList())

        val afterBatch1 = store.currentState()
        assertEquals(1L, afterBatch1.latestSeq)

        val (upserted1, deleted1) = store.changesSince(0L, 1L)
        assertEquals(listOf(tx1, tx2), upserted1)
        assertTrue(deleted1.isEmpty())

        val tx3 = "00000000000000000000000000000003"
        store.recordChanges(emptyList(), listOf(tx3))

        val afterBatch2 = store.currentState()
        assertEquals(2L, afterBatch2.latestSeq)

        val (upserted2, deleted2) = store.changesSince(1L, 2L)
        assertTrue(upserted2.isEmpty())
        assertEquals(listOf(tx3), deleted2)
    }

    @Test
    fun testDeletedWinsWhenGuidAppearsInBothLists() {
        val store = TransactionSyncStore(tempFile.absolutePath)
        val tx1 = "00000000000000000000000000000001"

        store.recordChanges(listOf(tx1), listOf(tx1))

        val (upserted, deleted) = store.changesSince(0L, 1L)
        assertTrue(upserted.isEmpty())
        assertEquals(listOf(tx1), deleted)
    }

    @Test
    fun testResetEpochRotatesEpochAndClearsState() {
        val store = TransactionSyncStore(tempFile.absolutePath)
        val tx1 = "00000000000000000000000000000001"

        store.recordChanges(listOf(tx1), emptyList())
        val initial = store.currentState()
        assertEquals(1L, initial.latestSeq)

        val resetCursor = store.resetEpoch()
        assertNotEquals(initial.epoch, resetCursor.epoch)
        assertEquals(0L, resetCursor.latestSeq)

        val currentState = store.currentState()
        assertEquals(resetCursor.epoch, currentState.epoch)
        assertEquals(0L, currentState.latestSeq)

        val (upserted, deleted) = store.changesSince(0L, 10L)
        assertTrue(upserted.isEmpty())
        assertTrue(deleted.isEmpty())
    }
}
