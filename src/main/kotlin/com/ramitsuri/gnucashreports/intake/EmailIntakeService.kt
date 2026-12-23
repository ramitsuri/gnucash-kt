@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import com.ramitsuri.gnucashreports.ledger.HistoryIndex
import com.ramitsuri.gnucashreports.ledger.NotFoundException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class IntakeSyncResult(
    val fetched: Int,
    val inserted: Int,
    val duplicatesSkipped: Int,
    val parseFailed: Int,
    val deletedFromRelay: Int,
    val errorMessage: String? = null,
)

enum class IntakeTrigger(val value: String) {
    SCHEDULED("scheduled"),
    MANUAL("manual"),
}

class IntakeDisabledException(message: String) : IllegalStateException(message)

class EmailIntakeService(
    val config: EmailIntakeConfig,
    val store: StagingInboxStore,
    val relayClient: FirestoreRelayClient,
    val pipeline: EmailParserPipeline = EmailParserPipeline(matchers = config.accountMatchers),
    val historyIndexSupplier: (() -> HistoryIndex?)? = null,
) {
    private val syncMutex = Mutex()

    private val isSyncingRef = AtomicBoolean(false)
    private val lastSyncAtRef = AtomicReference<String?>(null)
    private val lastSyncErrorRef = AtomicReference<String?>(null)

    val isSyncing: Boolean
        get() = isSyncingRef.get()

    val lastSyncAt: String?
        get() = lastSyncAtRef.get()

    val lastSyncError: String?
        get() = lastSyncErrorRef.get()

    suspend fun syncOnce(trigger: IntakeTrigger): IntakeSyncResult {
        if (!config.enabled) {
            throw IntakeDisabledException("Email intake is disabled in configuration")
        }
        return syncMutex.withLock {
            isSyncingRef.set(true)
            try {
                executeSync(trigger)
            } finally {
                isSyncingRef.set(false)
            }
        }
    }

    private suspend fun executeSync(trigger: IntakeTrigger): IntakeSyncResult {
        val startedAt = Instant.now().toString()
        val runId = store.recordIntakeRun(
            IntakeRunRecord(
                startedAt = startedAt,
                trigger = trigger.value,
            ),
        )

        val fetchedDocs = try {
            relayClient.listIncomingEmails()
        } catch (e: Exception) {
            val errMsg = "Failed to list incoming emails: ${e.message}"
            lastSyncErrorRef.set(errMsg)
            store.finishIntakeRun(
                runId,
                IntakeRunStats(
                    finishedAt = Instant.now().toString(),
                    errorMessage = errMsg,
                ),
            )
            return IntakeSyncResult(
                fetched = 0,
                inserted = 0,
                duplicatesSkipped = 0,
                parseFailed = 0,
                deletedFromRelay = 0,
                errorMessage = errMsg,
            )
        }

        val validDocs = fetchedDocs.filter { !it.isMalformed }
        val malformedDocs = fetchedDocs.filter { it.isMalformed }

        val historyIndex = if (validDocs.isNotEmpty()) {
            historyIndexSupplier?.invoke()
        } else {
            null
        }

        var insertedCount = 0
        var duplicateSkippedCount = 0
        var parseFailedCount = 0
        var deletedFromRelayCount = 0
        val errorMessages = mutableListOf<String>()

        for (doc in validDocs) {
            val rawEmail = doc.toRawEmail()
            val insertResult = try {
                store.insertRawIfAbsent(rawEmail)
            } catch (e: Exception) {
                errorMessages.add("Failed to insert candidate ${doc.docId}: ${e.message}")
                continue
            }

            when (insertResult) {
                is InsertResult.Inserted -> {
                    val outcome = try {
                        pipeline.process(rawEmail, historyIndex)
                    } catch (e: Exception) {
                        ParsedCandidateResult(
                            status = CandidateStatus.NEEDS_ATTENTION,
                            parseConfidence = ParseConfidence.FAILED,
                            parseError = "Parser exception: ${e.message ?: e::class.simpleName}",
                        )
                    }
                    try {
                        store.updateParsedFields(insertResult.id, outcome)
                    } catch (e: Exception) {
                        errorMessages.add(
                            "Failed to update parsed fields for ${doc.docId}: ${e.message}",
                        )
                        continue
                    }
                    insertedCount++
                    if (outcome.status == CandidateStatus.NEEDS_ATTENTION) {
                        parseFailedCount++
                    }
                }
                is InsertResult.DuplicateSkipped -> {
                    val existing = store.getById(insertResult.existingId)
                    if (existing != null && existing.parseConfidence == null && existing.parserId == null) {
                        val outcome = try {
                            pipeline.process(rawEmail, historyIndex)
                        } catch (e: Exception) {
                            ParsedCandidateResult(
                                status = CandidateStatus.NEEDS_ATTENTION,
                                parseConfidence = ParseConfidence.FAILED,
                                parseError = "Parser exception: ${e.message ?: e::class.simpleName}",
                            )
                        }
                        try {
                            store.updateParsedFields(existing.id, outcome)
                        } catch (e: Exception) {
                            errorMessages.add(
                                "Failed to recover parsed fields for ${doc.docId}: ${e.message}",
                            )
                            continue
                        }
                    }
                    duplicateSkippedCount++
                }
            }

            // Only delete document from Firestore AFTER local SQLite commit succeeds
            try {
                relayClient.deleteDocument(doc.documentName)
                deletedFromRelayCount++
            } catch (e: Exception) {
                errorMessages.add("Failed to delete document ${doc.docId} from relay: ${e.message}")
            }
        }

        for (doc in malformedDocs) {
            parseFailedCount++
            val msg = "Malformed email document ${doc.docId}: missing required gmailAccount or messageId"
            errorMessages.add(msg)
        }

        val finishedAt = Instant.now().toString()
        val combinedError = if (errorMessages.isNotEmpty()) {
            errorMessages.joinToString("; ")
        } else {
            null
        }
        store.finishIntakeRun(
            runId,
            IntakeRunStats(
                finishedAt = finishedAt,
                fetchedCount = fetchedDocs.size,
                insertedCount = insertedCount,
                duplicateSkippedCount = duplicateSkippedCount,
                parseFailedCount = parseFailedCount,
                deletedFromRelayCount = deletedFromRelayCount,
                errorMessage = combinedError,
            ),
        )

        lastSyncAtRef.set(finishedAt)
        lastSyncErrorRef.set(combinedError)

        return IntakeSyncResult(
            fetched = fetchedDocs.size,
            inserted = insertedCount,
            duplicatesSkipped = duplicateSkippedCount,
            parseFailed = parseFailedCount,
            deletedFromRelay = deletedFromRelayCount,
            errorMessage = combinedError,
        )
    }

    fun reparseCandidate(id: Long): StoredCandidate {
        val candidate = store.getById(id)
            ?: throw NotFoundException("Candidate $id not found")
        if (candidate.status != CandidateStatus.PENDING && candidate.status != CandidateStatus.NEEDS_ATTENTION) {
            throw InvalidCandidateStateException(
                "Cannot re-parse candidate $id in status ${candidate.status.value}",
            )
        }

        val rawEmail = candidate.toRawEmail()
        val historyIndex = historyIndexSupplier?.invoke()
        val outcome = pipeline.process(rawEmail, historyIndex)
        store.updateParsedFields(id, outcome)
        return store.getById(id)!!
    }
}
