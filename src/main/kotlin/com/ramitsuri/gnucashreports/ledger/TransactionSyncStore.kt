@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.ledger

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class SyncCursor(
    val epoch: String,
    val latestSeq: Long,
)

class TransactionSyncStore(val dbPath: String) {

    private val writeLock = ReentrantLock()

    init {
        val file = File(dbPath)
        file.parentFile?.mkdirs()
        initDb()
    }

    private fun <T> withConnection(block: (Connection) -> T): T {
        val url = "jdbc:sqlite:$dbPath"
        return DriverManager.getConnection(url).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA journal_mode = WAL;")
                stmt.execute("PRAGMA busy_timeout = 10000;")
                stmt.execute("PRAGMA foreign_keys = ON;")
            }
            block(conn)
        }
    }

    private fun <T> withTransaction(block: (Connection) -> T): T = writeLock.withLock {
        withConnection { conn ->
            val originalAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                val result = block(conn)
                conn.commit()
                result
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = originalAutoCommit
            }
        }
    }

    private fun initDb() = writeLock.withLock {
        withConnection { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    );
                    """.trimIndent(),
                )

                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS tx_sync_state (
                        tx_guid TEXT PRIMARY KEY,
                        seq INTEGER NOT NULL,
                        deleted INTEGER NOT NULL,
                        updated_at TEXT NOT NULL
                    );
                    """.trimIndent(),
                )

                stmt.execute(
                    """
                    CREATE INDEX IF NOT EXISTS idx_tx_sync_state_seq ON tx_sync_state(seq);
                    """.trimIndent(),
                )

                val hasEpoch = conn.prepareStatement(
                    "SELECT 1 FROM meta WHERE key = 'tx_sync_epoch';",
                ).use { stmtMeta ->
                    stmtMeta.executeQuery().use { rs -> rs.next() }
                }

                if (!hasEpoch) {
                    conn.prepareStatement(
                        "INSERT INTO meta (key, value) VALUES ('tx_sync_epoch', ?);",
                    ).use { stmtInsert ->
                        stmtInsert.setString(1, UUID.randomUUID().toString())
                        stmtInsert.executeUpdate()
                    }
                }

                val hasSeq = conn.prepareStatement(
                    "SELECT 1 FROM meta WHERE key = 'tx_sync_seq';",
                ).use { stmtMeta ->
                    stmtMeta.executeQuery().use { rs -> rs.next() }
                }

                if (!hasSeq) {
                    conn.prepareStatement(
                        "INSERT INTO meta (key, value) VALUES ('tx_sync_seq', '0');",
                    ).use { stmtInsert ->
                        stmtInsert.executeUpdate()
                    }
                }
            }
        }
    }

    fun currentState(): SyncCursor = withConnection { conn ->
        val epoch = conn.prepareStatement("SELECT value FROM meta WHERE key = 'tx_sync_epoch';").use { stmt ->
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getString("value") else ""
            }
        }

        val seq = conn.prepareStatement("SELECT value FROM meta WHERE key = 'tx_sync_seq';").use { stmt ->
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getString("value").toLongOrNull() ?: 0L else 0L
            }
        }

        SyncCursor(epoch = epoch, latestSeq = seq)
    }

    fun recordChanges(upsertedGuids: List<String>, deletedGuids: List<String>) {
        if (upsertedGuids.isEmpty() && deletedGuids.isEmpty()) return

        withTransaction { conn ->
            val currentSeq = conn.prepareStatement("SELECT value FROM meta WHERE key = 'tx_sync_seq';").use { stmt ->
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getString("value").toLongOrNull() ?: 0L else 0L
                }
            }

            val newSeq = currentSeq + 1

            conn.prepareStatement("UPDATE meta SET value = ? WHERE key = 'tx_sync_seq';").use { stmt ->
                stmt.setString(1, newSeq.toString())
                stmt.executeUpdate()
            }

            val now = Instant.now().toString()

            val deletedSet = deletedGuids.toSet()
            val effectiveUpserts = upsertedGuids.filter { it !in deletedSet }

            if (effectiveUpserts.isNotEmpty()) {
                conn.prepareStatement(
                    """
                    INSERT INTO tx_sync_state (tx_guid, seq, deleted, updated_at)
                    VALUES (?, ?, 0, ?)
                    ON CONFLICT(tx_guid) DO UPDATE SET
                        seq = excluded.seq,
                        deleted = excluded.deleted,
                        updated_at = excluded.updated_at;
                    """.trimIndent(),
                ).use { stmt ->
                    for (guid in effectiveUpserts) {
                        stmt.setString(1, guid)
                        stmt.setLong(2, newSeq)
                        stmt.setString(3, now)
                        stmt.executeUpdate()
                    }
                }
            }

            if (deletedGuids.isNotEmpty()) {
                conn.prepareStatement(
                    """
                    INSERT INTO tx_sync_state (tx_guid, seq, deleted, updated_at)
                    VALUES (?, ?, 1, ?)
                    ON CONFLICT(tx_guid) DO UPDATE SET
                        seq = excluded.seq,
                        deleted = excluded.deleted,
                        updated_at = excluded.updated_at;
                    """.trimIndent(),
                ).use { stmt ->
                    for (guid in deletedGuids) {
                        stmt.setString(1, guid)
                        stmt.setLong(2, newSeq)
                        stmt.setString(3, now)
                        stmt.executeUpdate()
                    }
                }
            }
        }
    }

    fun changesSince(sinceSeq: Long, maxSeq: Long): Pair<List<String>, List<String>> = withConnection { conn ->
        val upsertedGuids = ArrayList<String>()
        val deletedGuids = ArrayList<String>()

        val sql = """
            SELECT tx_guid, deleted
            FROM tx_sync_state
            WHERE seq > ? AND seq <= ?
            ORDER BY seq ASC;
        """.trimIndent()

        conn.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, sinceSeq)
            stmt.setLong(2, maxSeq)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val guid = rs.getString("tx_guid") ?: continue
                    val deleted = rs.getInt("deleted")
                    if (deleted == 1) {
                        deletedGuids.add(guid)
                    } else {
                        upsertedGuids.add(guid)
                    }
                }
            }
        }

        Pair(upsertedGuids, deletedGuids)
    }

    fun resetEpoch(): SyncCursor = withTransaction { conn ->
        val newEpoch = UUID.randomUUID().toString()

        conn.prepareStatement("UPDATE meta SET value = ? WHERE key = 'tx_sync_epoch';").use { stmt ->
            stmt.setString(1, newEpoch)
            stmt.executeUpdate()
        }

        conn.prepareStatement("UPDATE meta SET value = '0' WHERE key = 'tx_sync_seq';").use { stmt ->
            stmt.executeUpdate()
        }

        conn.prepareStatement("DELETE FROM tx_sync_state;").use { stmt ->
            stmt.executeUpdate()
        }

        SyncCursor(epoch = newEpoch, latestSeq = 0L)
    }
}
