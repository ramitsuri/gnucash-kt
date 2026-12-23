@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import com.ramitsuri.gnucashreports.ledger.NotFoundException
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.Statement
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class StagingInboxStore(val dbPath: String) {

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
                    CREATE TABLE IF NOT EXISTS intake_runs (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        started_at TEXT NOT NULL,
                        finished_at TEXT,
                        trigger TEXT NOT NULL,
                        fetched_count INTEGER NOT NULL DEFAULT 0,
                        inserted_count INTEGER NOT NULL DEFAULT 0,
                        duplicate_skipped_count INTEGER NOT NULL DEFAULT 0,
                        parse_failed_count INTEGER NOT NULL DEFAULT 0,
                        deleted_from_relay_count INTEGER NOT NULL DEFAULT 0,
                        error_message TEXT
                    );
                    """.trimIndent(),
                )

                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS candidate_transactions (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        gmail_account TEXT NOT NULL,
                        gmail_message_id TEXT NOT NULL,
                        gmail_thread_id TEXT,
                        relay_doc_id TEXT NOT NULL,
                        sender TEXT NOT NULL,
                        recipient TEXT,
                        subject TEXT NOT NULL,
                        received_at TEXT NOT NULL,
                        ingested_at TEXT NOT NULL,
                        raw_plain_body TEXT NOT NULL DEFAULT '',
                        raw_html_body TEXT NOT NULL DEFAULT '',
                        body_truncated INTEGER NOT NULL DEFAULT 0,
                        status TEXT NOT NULL,
                        parse_confidence TEXT,
                        parser_id TEXT,
                        parse_error TEXT,
                        tx_kind TEXT,
                        matched_account_guid TEXT,
                        matched_account_matcher_id TEXT,
                        amount_cents INTEGER,
                        post_date TEXT,
                        raw_merchant TEXT,
                        suggested_description TEXT,
                        suggested_source_account_guid TEXT,
                        suggested_destination_account_guid TEXT,
                        alternate_suggestions_json TEXT,
                        pending_ledger_tx_guid TEXT,
                        ledger_tx_guid TEXT,
                        dismiss_reason TEXT,
                        reviewed_at TEXT,
                        UNIQUE(gmail_account, gmail_message_id)
                    );
                    """.trimIndent(),
                )

                stmt.execute(
                    """
                    CREATE INDEX IF NOT EXISTS idx_candidate_status_received
                        ON candidate_transactions(status, received_at DESC);
                    """.trimIndent(),
                )

                stmt.execute(
                    """
                    CREATE INDEX IF NOT EXISTS idx_candidate_amount_date
                        ON candidate_transactions(amount_cents, post_date);
                    """.trimIndent(),
                )

                stmt.execute(
                    """
                    INSERT OR REPLACE INTO meta (key, value) VALUES ('schema_version', '1');
                    """.trimIndent(),
                )
            }
        }
    }

    fun insertRawIfAbsent(
        email: RawEmail,
        initialStatus: CandidateStatus = CandidateStatus.NEEDS_ATTENTION,
    ): InsertResult = writeLock.withLock {
        withConnection { conn ->
            val now = Instant.now().toString()
            val sql = """
                INSERT OR IGNORE INTO candidate_transactions (
                    gmail_account, gmail_message_id, gmail_thread_id, relay_doc_id,
                    sender, recipient, subject, received_at, ingested_at,
                    raw_plain_body, raw_html_body, body_truncated, status
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()

            conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).use { stmt ->
                stmt.setString(1, email.gmailAccount)
                stmt.setString(2, email.gmailMessageId)
                stmt.setString(3, email.gmailThreadId)
                stmt.setString(4, email.relayDocId)
                stmt.setString(5, email.sender)
                stmt.setString(6, email.recipient)
                stmt.setString(7, email.subject)
                stmt.setString(8, email.receivedAt)
                stmt.setString(9, now)
                stmt.setString(10, email.rawPlainBody)
                stmt.setString(11, email.rawHtmlBody)
                stmt.setInt(12, if (email.bodyTruncated) 1 else 0)
                stmt.setString(13, initialStatus.value)

                val rows = stmt.executeUpdate()
                if (rows > 0) {
                    stmt.generatedKeys.use { generatedKeys ->
                        if (generatedKeys.next()) {
                            InsertResult.Inserted(generatedKeys.getLong(1))
                        } else {
                            conn.prepareStatement(
                                "SELECT id FROM candidate_transactions WHERE gmail_account = ? AND gmail_message_id = ?",
                            ).use { selectStmt ->
                                selectStmt.setString(1, email.gmailAccount)
                                selectStmt.setString(2, email.gmailMessageId)
                                selectStmt.executeQuery().use { rs ->
                                    rs.next()
                                    InsertResult.Inserted(rs.getLong("id"))
                                }
                            }
                        }
                    }
                } else {
                    conn.prepareStatement(
                        "SELECT id FROM candidate_transactions WHERE gmail_account = ? AND gmail_message_id = ?",
                    ).use { selectStmt ->
                        selectStmt.setString(1, email.gmailAccount)
                        selectStmt.setString(2, email.gmailMessageId)
                        selectStmt.executeQuery().use { rs ->
                            if (rs.next()) {
                                InsertResult.DuplicateSkipped(rs.getLong("id"))
                            } else {
                                error(
                                    "Insert failed for gmailAccount=${email.gmailAccount}, gmailMessageId=${email.gmailMessageId}",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun updateParsedFields(id: Long, parsedResult: ParsedCandidateResult) = writeLock.withLock {
        withConnection { conn ->
            val sql = """
                UPDATE candidate_transactions SET
                    status = ?,
                    parse_confidence = ?,
                    parser_id = ?,
                    parse_error = ?,
                    tx_kind = ?,
                    matched_account_guid = ?,
                    matched_account_matcher_id = ?,
                    amount_cents = ?,
                    post_date = ?,
                    raw_merchant = ?,
                    suggested_description = ?,
                    suggested_source_account_guid = ?,
                    suggested_destination_account_guid = ?,
                    alternate_suggestions_json = ?
                WHERE id = ?
            """.trimIndent()

            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, parsedResult.status.value)
                stmt.setString(2, parsedResult.parseConfidence?.value)
                stmt.setString(3, parsedResult.parserId)
                stmt.setString(4, parsedResult.parseError)
                stmt.setString(5, parsedResult.txKind?.value)
                stmt.setString(6, parsedResult.matchedAccountGuid)
                stmt.setString(7, parsedResult.matchedAccountMatcherId)
                if (parsedResult.amountCents != null) {
                    stmt.setLong(8, parsedResult.amountCents)
                } else {
                    stmt.setNull(8, java.sql.Types.INTEGER)
                }
                stmt.setString(9, parsedResult.postDate)
                stmt.setString(10, parsedResult.rawMerchant)
                stmt.setString(11, parsedResult.suggestedDescription)
                stmt.setString(12, parsedResult.suggestedSourceAccountGuid)
                stmt.setString(13, parsedResult.suggestedDestinationAccountGuid)
                stmt.setString(14, parsedResult.alternateSuggestionsJson)
                stmt.setLong(15, id)

                stmt.executeUpdate()
            }
        }
    }

    fun getById(id: Long): StoredCandidate? = withConnection { conn ->
        getByIdInternal(conn, id)
    }

    private fun getByIdInternal(conn: Connection, id: Long): StoredCandidate? =
        conn.prepareStatement("SELECT * FROM candidate_transactions WHERE id = ?").use { stmt ->
            stmt.setLong(1, id)
            stmt.executeQuery().use { rs ->
                if (rs.next()) mapStoredCandidate(rs) else null
            }
        }

    fun list(
        statusFilter: StatusFilter,
        limit: Int = 50,
        offset: Int = 0,
    ): Pair<Int, List<StoredCandidate>> = withConnection { conn ->
        val whereClause = if (statusFilter.sqlClause.isNotBlank()) {
            "WHERE ${statusFilter.sqlClause}"
        } else {
            ""
        }

        val countSql = "SELECT COUNT(*) FROM candidate_transactions $whereClause"
        val totalCount = conn.prepareStatement(countSql).use { countStmt ->
            countStmt.executeQuery().use { countRs ->
                countRs.next()
                countRs.getInt(1)
            }
        }

        val querySql = """
            SELECT * FROM candidate_transactions
            $whereClause
            ORDER BY received_at DESC, id DESC
            LIMIT ? OFFSET ?
        """.trimIndent()
        val list = mutableListOf<StoredCandidate>()
        conn.prepareStatement(querySql).use { queryStmt ->
            queryStmt.setInt(1, limit)
            queryStmt.setInt(2, offset)
            queryStmt.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(mapStoredCandidate(rs))
                }
            }
        }

        Pair(totalCount, list)
    }

    fun listActiveForMatching(): List<StoredCandidate> = withConnection { conn ->
        val sql = """
            SELECT * FROM candidate_transactions
            WHERE status IN ('pending', 'needs_attention')
            ORDER BY received_at DESC, id DESC
        """.trimIndent()
        val list = mutableListOf<StoredCandidate>()
        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(mapStoredCandidate(rs))
                }
            }
        }
        list
    }

    fun countsByStatus(): StatusCounts = withConnection { conn ->
        val sql = "SELECT status, COUNT(*) as cnt FROM candidate_transactions GROUP BY status"
        var pending = 0
        var needsAttention = 0
        var approving = 0
        var approved = 0
        var dismissed = 0
        var total = 0

        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val statusStr = rs.getString("status")
                    val cnt = rs.getInt("cnt")
                    total += cnt
                    when (CandidateStatus.fromValue(statusStr)) {
                        CandidateStatus.PENDING -> pending += cnt
                        CandidateStatus.NEEDS_ATTENTION -> needsAttention += cnt
                        CandidateStatus.APPROVING -> approving += cnt
                        CandidateStatus.APPROVED -> approved += cnt
                        CandidateStatus.DISMISSED -> dismissed += cnt
                        null -> {}
                    }
                }
            }
        }

        StatusCounts(
            pending = pending,
            needsAttention = needsAttention,
            approving = approving,
            approved = approved,
            dismissed = dismissed,
            total = total,
        )
    }

    fun latestIntakeRun(): IntakeRunRecord? = withConnection { conn ->
        val sql = "SELECT * FROM intake_runs ORDER BY id DESC LIMIT 1"
        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    IntakeRunRecord(
                        id = rs.getLong("id"),
                        startedAt = rs.getString("started_at"),
                        finishedAt = rs.getString("finished_at"),
                        trigger = rs.getString("trigger"),
                        fetchedCount = rs.getInt("fetched_count"),
                        insertedCount = rs.getInt("inserted_count"),
                        duplicateSkippedCount = rs.getInt("duplicate_skipped_count"),
                        parseFailedCount = rs.getInt("parse_failed_count"),
                        deletedFromRelayCount = rs.getInt("deleted_from_relay_count"),
                        errorMessage = rs.getString("error_message"),
                    )
                } else {
                    null
                }
            }
        }
    }

    fun recordIntakeRun(run: IntakeRunRecord): Long = writeLock.withLock {
        withConnection { conn ->
            val sql = """
                INSERT INTO intake_runs (
                    started_at, finished_at, trigger, fetched_count, inserted_count,
                    duplicate_skipped_count, parse_failed_count, deleted_from_relay_count, error_message
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
            conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).use { stmt ->
                stmt.setString(1, run.startedAt)
                stmt.setString(2, run.finishedAt)
                stmt.setString(3, run.trigger)
                stmt.setInt(4, run.fetchedCount)
                stmt.setInt(5, run.insertedCount)
                stmt.setInt(6, run.duplicateSkippedCount)
                stmt.setInt(7, run.parseFailedCount)
                stmt.setInt(8, run.deletedFromRelayCount)
                stmt.setString(9, run.errorMessage)

                stmt.executeUpdate()
                stmt.generatedKeys.use { generatedKeys ->
                    if (generatedKeys.next()) {
                        generatedKeys.getLong(1)
                    } else {
                        conn.prepareStatement(
                            "SELECT id FROM intake_runs ORDER BY id DESC LIMIT 1",
                        ).use { sel ->
                            sel.executeQuery().use { rs ->
                                rs.next()
                                rs.getLong(1)
                            }
                        }
                    }
                }
            }
        }
    }

    fun finishIntakeRun(id: Long, stats: IntakeRunStats) = writeLock.withLock {
        withConnection { conn ->
            val sql = """
                UPDATE intake_runs SET
                    finished_at = ?,
                    fetched_count = ?,
                    inserted_count = ?,
                    duplicate_skipped_count = ?,
                    parse_failed_count = ?,
                    deleted_from_relay_count = ?,
                    error_message = ?
                WHERE id = ?
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, stats.finishedAt)
                stmt.setInt(2, stats.fetchedCount)
                stmt.setInt(3, stats.insertedCount)
                stmt.setInt(4, stats.duplicateSkippedCount)
                stmt.setInt(5, stats.parseFailedCount)
                stmt.setInt(6, stats.deletedFromRelayCount)
                stmt.setString(7, stats.errorMessage)
                stmt.setLong(8, id)

                stmt.executeUpdate()
            }
        }
    }

    fun beginApproving(id: Long, candidateGuid: String): StoredCandidate =
        beginApprovingWithPriorStatus(id, candidateGuid).first

    fun beginApprovingWithPriorStatus(
        id: Long,
        candidateGuid: String,
    ): Pair<StoredCandidate, CandidateStatus> = withTransaction { conn ->
        val candidate = getByIdInternal(conn, id)
            ?: throw NotFoundException("Candidate $id not found")
        if (candidate.status != CandidateStatus.PENDING && candidate.status != CandidateStatus.NEEDS_ATTENTION) {
            throw InvalidCandidateStateException(
                "Candidate $id cannot transition to approving from status ${candidate.status.value}",
            )
        }

        val priorStatus = candidate.status
        val guidToUse = if (!candidate.pendingLedgerTxGuid.isNullOrBlank()) {
            candidate.pendingLedgerTxGuid
        } else {
            candidateGuid
        }

        conn.prepareStatement(
            "UPDATE candidate_transactions SET status = 'approving', pending_ledger_tx_guid = ? WHERE id = ?",
        ).use { stmt ->
            stmt.setString(1, guidToUse)
            stmt.setLong(2, id)
            stmt.executeUpdate()
        }

        Pair(getByIdInternal(conn, id)!!, priorStatus)
    }

    fun markApproved(
        id: Long,
        ledgerTxGuid: String,
        reviewedAt: String = Instant.now().toString(),
        dismissCounterpartIds: List<Long> = emptyList(),
    ): List<Long> = withTransaction { conn ->
        conn.prepareStatement(
            "UPDATE candidate_transactions SET status = 'approved', ledger_tx_guid = ?, reviewed_at = ? WHERE id = ? AND status = 'approving'",
        ).use { stmtApproved ->
            stmtApproved.setString(1, ledgerTxGuid)
            stmtApproved.setString(2, reviewedAt)
            stmtApproved.setLong(3, id)
            val updated = stmtApproved.executeUpdate()
            if (updated == 0) {
                val current = getByIdInternal(conn, id)
                    ?: throw NotFoundException("Candidate $id not found")
                throw InvalidCandidateStateException(
                    "Candidate $id cannot transition to approved from status ${current.status.value}",
                )
            }
        }

        val actuallyDismissed = mutableListOf<Long>()
        if (dismissCounterpartIds.isNotEmpty()) {
            conn.prepareStatement(
                """
                UPDATE candidate_transactions
                SET status = 'dismissed', dismiss_reason = 'transfer_counterpart', reviewed_at = ?
                WHERE id = ? AND status IN ('pending', 'needs_attention')
                """.trimIndent(),
            ).use { stmtDismiss ->
                for (counterpartId in dismissCounterpartIds.distinct()) {
                    if (counterpartId == id) continue
                    stmtDismiss.setString(1, reviewedAt)
                    stmtDismiss.setLong(2, counterpartId)
                    if (stmtDismiss.executeUpdate() > 0) {
                        actuallyDismissed.add(counterpartId)
                    }
                }
            }
        }
        actuallyDismissed
    }

    fun revertApproving(
        id: Long,
        restoreStatus: CandidateStatus,
        clearPendingGuid: Boolean = false,
    ) = writeLock.withLock {
        withConnection { conn ->
            val sql = if (clearPendingGuid) {
                "UPDATE candidate_transactions SET status = ?, pending_ledger_tx_guid = NULL WHERE id = ? AND status = 'approving'"
            } else {
                "UPDATE candidate_transactions SET status = ? WHERE id = ? AND status = 'approving'"
            }
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, restoreStatus.value)
                stmt.setLong(2, id)
                stmt.executeUpdate()
            }
        }
    }

    fun markDismissed(
        id: Long,
        reason: DismissReason,
        reviewedAt: String = Instant.now().toString(),
    ) = withTransaction { conn ->
        val candidate = getByIdInternal(conn, id)
            ?: throw NotFoundException("Candidate $id not found")
        if (candidate.status != CandidateStatus.PENDING && candidate.status != CandidateStatus.NEEDS_ATTENTION) {
            throw InvalidCandidateStateException(
                "Candidate $id cannot transition to dismissed from status ${candidate.status.value}",
            )
        }

        conn.prepareStatement(
            "UPDATE candidate_transactions SET status = 'dismissed', dismiss_reason = ?, reviewed_at = ? WHERE id = ?",
        ).use { stmt ->
            stmt.setString(1, reason.value)
            stmt.setString(2, reviewedAt)
            stmt.setLong(3, id)
            stmt.executeUpdate()
        }
    }

    fun listStuckApproving(): List<StoredCandidate> = withConnection { conn ->
        val sql = "SELECT * FROM candidate_transactions WHERE status = 'approving' ORDER BY received_at DESC, id DESC"
        val list = mutableListOf<StoredCandidate>()
        conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    list.add(mapStoredCandidate(rs))
                }
            }
        }
        list
    }

    private fun mapStoredCandidate(rs: ResultSet): StoredCandidate {
        val amountCentsObj = rs.getObject("amount_cents")
        val amountCents = (amountCentsObj as? Number)?.toLong()

        return StoredCandidate(
            id = rs.getLong("id"),
            gmailAccount = rs.getString("gmail_account"),
            gmailMessageId = rs.getString("gmail_message_id"),
            gmailThreadId = rs.getString("gmail_thread_id"),
            relayDocId = rs.getString("relay_doc_id"),
            sender = rs.getString("sender"),
            recipient = rs.getString("recipient"),
            subject = rs.getString("subject"),
            receivedAt = rs.getString("received_at"),
            ingestedAt = rs.getString("ingested_at"),
            rawPlainBody = rs.getString("raw_plain_body"),
            rawHtmlBody = rs.getString("raw_html_body"),
            bodyTruncated = rs.getInt("body_truncated") != 0,
            status = CandidateStatus.fromValue(rs.getString("status")) ?: CandidateStatus.NEEDS_ATTENTION,
            parseConfidence = rs.getString(
                "parse_confidence",
            )?.let { ParseConfidence.fromValue(it) },
            parserId = rs.getString("parser_id"),
            parseError = rs.getString("parse_error"),
            txKind = rs.getString("tx_kind")?.let { TransactionKind.fromValue(it) },
            matchedAccountGuid = rs.getString("matched_account_guid"),
            matchedAccountMatcherId = rs.getString("matched_account_matcher_id"),
            amountCents = amountCents,
            postDate = rs.getString("post_date"),
            rawMerchant = rs.getString("raw_merchant"),
            suggestedDescription = rs.getString("suggested_description"),
            suggestedSourceAccountGuid = rs.getString("suggested_source_account_guid"),
            suggestedDestinationAccountGuid = rs.getString("suggested_destination_account_guid"),
            alternateSuggestionsJson = rs.getString("alternate_suggestions_json"),
            pendingLedgerTxGuid = rs.getString("pending_ledger_tx_guid"),
            ledgerTxGuid = rs.getString("ledger_tx_guid"),
            dismissReason = rs.getString("dismiss_reason")?.let { DismissReason.fromValue(it) },
            reviewedAt = rs.getString("reviewed_at"),
        )
    }
}
