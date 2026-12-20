package com.ramitsuri.gnucashreports.ledger

import java.io.File
import java.sql.DriverManager
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

object BackupManager {
    private val datePattern: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")

    fun getBackupFileName(dbPath: String, date: LocalDate = LocalDate.now(ZoneOffset.UTC)): String {
        val dateStr = datePattern.format(date)
        return "$dbPath.$dateStr.backup"
    }

    /**
     * Creates a daily backup snapshot of [dbPath] if one does not already exist for today.
     * Uses SQLite's VACUUM INTO command.
     * Prunes backup files older than [backupRetentionDays].
     *
     * @return Path to today's backup file, or null if database file does not exist.
     */
    fun createDailyBackupIfNeeded(dbPath: String, backupRetentionDays: Int = 30): String? {
        val dbFile = File(dbPath)
        if (!dbFile.exists()) return null

        val backupPath = getBackupFileName(dbPath)
        val backupFile = File(backupPath)

        if (!backupFile.exists() || backupFile.length() == 0L) {
            val success = createBackup(dbPath, backupPath)
            if (!success || !backupFile.exists() || backupFile.length() == 0L) {
                throw IllegalStateException("Failed to create non-empty backup at $backupPath")
            }
        }

        pruneOldBackups(dbPath, backupRetentionDays)
        return backupPath
    }

    /**
     * Creates a SQLite backup at [destinationPath] using VACUUM INTO.
     */
    fun createBackup(dbPath: String, destinationPath: String): Boolean {
        val destFile = File(destinationPath)
        destFile.parentFile?.mkdirs()
        if (destFile.exists()) {
            destFile.delete()
        }

        val url = "jdbc:sqlite:$dbPath"
        DriverManager.getConnection(url).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA busy_timeout = 10000;")
                val sql = "VACUUM INTO '${destinationPath.replace("'", "''")}'"
                stmt.execute(sql)
            }
        }

        return destFile.exists() && destFile.length() > 0L
    }

    /**
     * Prunes backup files matching [dbPath].<YYYYMMDD>.backup older than [retentionDays].
     * @return Number of pruned backup files.
     */
    fun pruneOldBackups(dbPath: String, retentionDays: Int = 30): Int {
        val dbFile = File(dbPath)
        val parentDir = dbFile.parentFile ?: return 0
        val dbFileName = dbFile.name

        val regex = Regex("^${Regex.escape(dbFileName)}\\.(\\d{8})\\.backup$")
        val cutoffDate = LocalDate.now(ZoneOffset.UTC).minusDays(retentionDays.toLong())

        val backupFiles = parentDir.listFiles { _, name -> regex.matches(name) } ?: return 0
        var prunedCount = 0

        for (file in backupFiles) {
            val match = regex.find(file.name) ?: continue
            val dateStr = match.groupValues[1]
            try {
                val fileDate = LocalDate.parse(dateStr, datePattern)
                if (fileDate.isBefore(cutoffDate)) {
                    if (file.delete()) {
                        prunedCount++
                    }
                }
            } catch (_: Exception) {
                // If filename date parsing fails, check last modified date
                val modifiedDate = LocalDate.ofInstant(
                    java.time.Instant.ofEpochMilli(file.lastModified()),
                    ZoneOffset.UTC,
                )
                if (modifiedDate.isBefore(cutoffDate)) {
                    if (file.delete()) {
                        prunedCount++
                    }
                }
            }
        }

        return prunedCount
    }
}
