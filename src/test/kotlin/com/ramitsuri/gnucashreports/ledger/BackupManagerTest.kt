package com.ramitsuri.gnucashreports.ledger

import java.io.File
import java.sql.DriverManager
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BackupManagerTest {

    private fun createTestDb(file: File) {
        if (file.exists()) file.delete()
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """
                    CREATE TABLE test_table (id INTEGER PRIMARY KEY, name TEXT);
                    INSERT INTO test_table VALUES (1, 'Sample Data');
                    """.trimIndent(),
                )
            }
        }
    }

    @Test
    fun testBackupCreationAndDailyDeduplication() {
        val tempDir =
            File(System.getProperty("java.io.tmpdir"), "backup_test_${System.currentTimeMillis()}")
        tempDir.mkdirs()
        val dbFile = File(tempDir, "test.gnucash")

        try {
            createTestDb(dbFile)

            val backupPath = BackupManager.createDailyBackupIfNeeded(
                dbFile.absolutePath,
                backupRetentionDays = 30,
            )
            assertNotNull(backupPath)

            val backupFile = File(backupPath)
            assertTrue(backupFile.exists())
            assertTrue(backupFile.length() > 0L)

            // Second call on same day should return the existing backup path
            val backupPath2 = BackupManager.createDailyBackupIfNeeded(
                dbFile.absolutePath,
                backupRetentionDays = 30,
            )
            assertEquals(backupPath, backupPath2)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testPruneOldBackups() {
        val tempDir =
            File(System.getProperty("java.io.tmpdir"), "prune_test_${System.currentTimeMillis()}")
        tempDir.mkdirs()
        val dbFile = File(tempDir, "sample.gnucash")

        try {
            createTestDb(dbFile)

            val formatter = DateTimeFormatter.ofPattern("yyyyMMdd")
            val today = LocalDate.now(ZoneOffset.UTC)

            // Create a backup file from 40 days ago
            val oldDateStr = formatter.format(today.minusDays(40))
            val oldBackupFile = File(tempDir, "sample.gnucash.$oldDateStr.backup")
            oldBackupFile.writeText("old backup content")

            // Create a backup file from 5 days ago
            val recentDateStr = formatter.format(today.minusDays(5))
            val recentBackupFile = File(tempDir, "sample.gnucash.$recentDateStr.backup")
            recentBackupFile.writeText("recent backup content")

            val pruned = BackupManager.pruneOldBackups(dbFile.absolutePath, retentionDays = 30)
            assertEquals(1, pruned)

            assertFalse(oldBackupFile.exists())
            assertTrue(recentBackupFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
