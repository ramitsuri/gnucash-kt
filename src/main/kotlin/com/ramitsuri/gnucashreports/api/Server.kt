@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.api

import com.ramitsuri.gnucashreports.intake.CandidateStatus
import com.ramitsuri.gnucashreports.intake.DismissReason
import com.ramitsuri.gnucashreports.intake.DuplicateAndTransferDetector
import com.ramitsuri.gnucashreports.intake.EmailIntakeConfig
import com.ramitsuri.gnucashreports.intake.EmailIntakeConfigLoader
import com.ramitsuri.gnucashreports.intake.EmailIntakeService
import com.ramitsuri.gnucashreports.intake.EmailParserPipeline
import com.ramitsuri.gnucashreports.intake.GoogleServiceAccountTokenProvider
import com.ramitsuri.gnucashreports.intake.HttpFirestoreRelayClient
import com.ramitsuri.gnucashreports.intake.IntakeDisabledException
import com.ramitsuri.gnucashreports.intake.IntakePoller
import com.ramitsuri.gnucashreports.intake.IntakeTrigger
import com.ramitsuri.gnucashreports.intake.InvalidCandidateStateException
import com.ramitsuri.gnucashreports.intake.ParseConfidence
import com.ramitsuri.gnucashreports.intake.StagingInboxStore
import com.ramitsuri.gnucashreports.intake.StatusCounts
import com.ramitsuri.gnucashreports.intake.StatusFilter
import com.ramitsuri.gnucashreports.intake.toRawEmail
import com.ramitsuri.gnucashreports.ledger.BackupManager
import com.ramitsuri.gnucashreports.ledger.DatabaseLockedException
import com.ramitsuri.gnucashreports.ledger.DateNormalization
import com.ramitsuri.gnucashreports.ledger.DuplicateGuidConflictException
import com.ramitsuri.gnucashreports.ledger.InvalidAccountException
import com.ramitsuri.gnucashreports.ledger.InvalidTransactionException
import com.ramitsuri.gnucashreports.ledger.LedgerReader
import com.ramitsuri.gnucashreports.ledger.LedgerWriter
import com.ramitsuri.gnucashreports.ledger.NotFoundException
import com.ramitsuri.gnucashreports.ledger.TransactionSyncStore
import com.ramitsuri.gnucashreports.ledger.SplitDraft
import com.ramitsuri.gnucashreports.ledger.TransactionDraft
import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.reports.ReportRegenerator
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

fun recoverStuckApproving(store: StagingInboxStore, reader: LedgerReader) {
    val stuckCandidates = store.listStuckApproving()
    val now = Instant.now().toString()
    for (candidate in stuckCandidates) {
        val guid = candidate.pendingLedgerTxGuid ?: continue
        if (reader.transactionExists(guid)) {
            store.markApproved(candidate.id, guid, now, emptyList())
        } else {
            val targetStatus = if (candidate.amountCents != null && candidate.postDate != null && candidate.txKind != null && candidate.parseConfidence != ParseConfidence.FAILED) {
                CandidateStatus.PENDING
            } else {
                CandidateStatus.NEEDS_ATTENTION
            }
            store.revertApproving(candidate.id, targetStatus, clearPendingGuid = true)
        }
    }
}

fun startServer(
    host: String = System.getenv("SERVER_HOST") ?: "127.0.0.1",
    port: Int = System.getenv("SERVER_PORT")?.toIntOrNull() ?: 8080,
    configPath: String = System.getenv("CONFIG_PATH") ?: "input/config.json",
) {
    val config = File(configPath).readText().let { Json.decodeFromString<Config>(it) }
    val reader = LedgerReader(config.file)
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val reportRegenerator = ReportRegenerator(config = config, scope = scope)
    val writer = LedgerWriter(
        dbPath = config.file,
        onMutation = { monthYear ->
            scope.launch {
                reportRegenerator.markDirty(monthYear)
            }
        },
    )

    val intakeConfigPath = System.getenv("EMAIL_INTAKE_CONFIG_PATH") ?: "input/email_intake.json"
    val intakeConfig = EmailIntakeConfigLoader.load(intakeConfigPath)
    val intakeStore = StagingInboxStore(intakeConfig.inboxDbPath)
    val syncStore = TransactionSyncStore(intakeConfig.inboxDbPath)

    writer.onTransactionsChanged = { upsertedGuids, deletedGuids ->
        syncStore.recordChanges(upsertedGuids, deletedGuids)
    }

    val intakeService = if (intakeConfig.enabled) {
        val tokenProvider =
            GoogleServiceAccountTokenProvider(intakeConfig.firebase.serviceAccountKeyPath)
        val relayClient = HttpFirestoreRelayClient(
            config = intakeConfig.firebase,
            tokenProvider = tokenProvider,
        )
        EmailIntakeService(
            config = intakeConfig,
            store = intakeStore,
            relayClient = relayClient,
            historyIndexSupplier = { reader.loadHistoryIndex() },
        )
    } else {
        null
    }

    recoverStuckApproving(intakeStore, reader)
    if (intakeConfig.enabled && intakeService != null) {
        val poller = IntakePoller(intakeService)
        poller.start(scope)
    }

    val integrity = reader.verifyLedgerIntegrity()
    println(
        "Ledger integrity on startup: healthy=${integrity.isHealthy}, " +
            "totalTx=${integrity.totalTransactions}, " +
            "unbalanced=${integrity.unbalancedTransactions}, " +
            "singleSplits=${integrity.singleSplitTransactions}",
    )

    embeddedServer(CIO, host = host, port = port) {
        apiModule(
            config = config,
            reader = reader,
            writer = writer,
            reportRegenerator = reportRegenerator,
            intakeService = intakeService,
            intakeStore = intakeStore,
            intakeConfig = intakeConfig,
            syncStore = syncStore,
        )
    }.start(wait = true)
}

fun Application.apiModule(
    config: Config,
    reader: LedgerReader,
    writer: LedgerWriter,
    reportRegenerator: ReportRegenerator,
    intakeService: EmailIntakeService? = null,
    intakeStore: StagingInboxStore? = null,
    intakeConfig: EmailIntakeConfig? = null,
    syncStore: TransactionSyncStore? = null,
) {
    val effectiveStore = intakeStore ?: intakeService?.store
    val effectiveConfig = intakeConfig ?: intakeService?.config
    val detector = DuplicateAndTransferDetector()

    install(ContentNegotiation) {
        json(
            Json {
                prettyPrint = true
                isLenient = true
                ignoreUnknownKeys = true
                encodeDefaults = true
            },
        )
    }

    install(StatusPages) {
        configureApiStatusPages()
    }

    routing {
        get("/api/health") {
            val integrity = reader.verifyLedgerIntegrity()
            val lockState = reader.checkLock()
            val lastRegenAt = reportRegenerator.getLastRegenAt()?.toString()
            val isDirty = reportRegenerator.isDirty()
            call.respond(
                HealthResponse(
                    status = "ok",
                    integrityHealthy = integrity.isHealthy,
                    lastReportRegenAt = lastRegenAt,
                    reportDirty = isDirty,
                    lockState = lockState.asString,
                ),
            )
        }

        get("/api/integrity") {
            val report = reader.verifyLedgerIntegrity()
            call.respond(report.toResponse())
        }

        get("/api/lock") {
            val lockState = reader.checkLock()
            call.respond(lockState.toResponse())
        }

        post("/api/lock/clear-stale") {
            writer.clearStaleLock(reader)
            call.respond(ClearStaleLockResponse(cleared = true))
        }

        post("/api/reports/regenerate") {
            val req = try {
                call.receiveNullable<RegenerateReportsRequest>()
            } catch (_: Exception) {
                null
            }
            val fullRegen = req?.fullRegen
                ?: call.request.queryParameters["fullRegen"]?.toBooleanStrictOrNull()
                ?: false
            val sinceStr = req?.since ?: call.request.queryParameters["since"]
            val sinceOverride = sinceStr?.let { DateNormalization.parseMonthYear(it) }

            if (fullRegen) {
                reportRegenerator.markFullRegen()
            } else if (sinceOverride != null) {
                reportRegenerator.markDirty(sinceOverride)
            }
            reportRegenerator.runNow(force = !fullRegen && sinceOverride == null)

            call.respond(
                RegenerateReportsResponse(
                    status = "completed",
                    fullRegen = fullRegen,
                    since = sinceStr,
                ),
            )
        }

        post("/api/backups/create") {
            val backupPath = BackupManager.createDailyBackupIfNeeded(config.file)
                ?: BackupManager.getBackupFileName(config.file).also { path ->
                    BackupManager.createBackup(config.file, path)
                }
            val size = File(backupPath).length()
            call.respond(CreateBackupResponse(path = backupPath, sizeBytes = size))
        }

        get("/api/accounts") {
            val accounts = reader.fetchAccounts()
                .map { it.toDto() }
                .sortedBy { it.fullPath.lowercase() }
            call.respond(accounts)
        }

        post("/api/accounts") {
            val dto = call.receive<CreateAccountRequest>()
            val account = writer.createAccount(dto, reader)
            reportRegenerator.markFullRegen()
            reportRegenerator.runNow()
            call.respond(io.ktor.http.HttpStatusCode.Created, account.toDto())
        }

        put("/api/accounts/{guid}") {
            val guid = call.parameters["guid"] ?: throw NotFoundException("Account GUID required")
            val dto = call.receive<UpdateAccountRequest>()
            val account = writer.updateAccount(guid, dto, reader)
            reportRegenerator.markFullRegen()
            reportRegenerator.runNow()
            call.respond(io.ktor.http.HttpStatusCode.OK, account.toDto())
        }

        delete("/api/accounts/{guid}") {
            val guid = call.parameters["guid"] ?: throw NotFoundException("Account GUID required")
            writer.deleteAccount(guid, reader)
            reportRegenerator.markFullRegen()
            reportRegenerator.runNow()
            call.respond(DeleteAccountResponse(deleted = true, guid = guid))
        }

        get("/api/accounts/{guid}/balance") {
            val guid = call.parameters["guid"] ?: throw NotFoundException("Account GUID required")
            val recursive = call.request.queryParameters["recursive"]?.toBooleanStrictOrNull()
                ?: true
            val balance = reader.getAccountBalance(guid, recursive = recursive)
            call.respond(
                AccountBalanceDto(
                    accountGuid = guid,
                    balanceCents = balance,
                    recursive = recursive,
                ),
            )
        }

        get("/api/accounts/{guid}/summary") {
            val guid = call.parameters["guid"] ?: throw NotFoundException("Account GUID required")
            val summary = reader.fetchAccountSummary(guid)
            call.respond(summary.toDto())
        }

        get("/api/accounts/{guid}/transactions") {
            val guid = call.parameters["guid"] ?: throw NotFoundException("Account GUID required")
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 250)
                .coerceAtLeast(0)
            val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0)
                .coerceAtLeast(0)
            val orderParam = call.request.queryParameters["order"] ?: "desc"
            val orderDescending = !orderParam.equals("asc", ignoreCase = true)
            val search = call.request.queryParameters["search"]?.ifBlank { null }

            val totalCount = reader.fetchAccountTransactionCount(guid, searchQuery = search)
            val items = reader.fetchAccountHistory(
                accountGuid = guid,
                limit = limit,
                offset = offset,
                orderDescending = orderDescending,
                searchQuery = search,
            ).map { it.toDto() }

            call.respond(
                AccountTransactionsResponse(
                    totalCount = totalCount,
                    items = items,
                ),
            )
        }

        get("/api/transactions/changes") {
            val store = syncStore ?: throw IllegalStateException("TransactionSyncStore is not configured.")
            val sinceSeqStr = call.request.queryParameters["sinceSeq"]
            val sinceSeq = if (sinceSeqStr != null) {
                try {
                    sinceSeqStr.toLong()
                } catch (_: Exception) {
                    throw IllegalArgumentException("Invalid sinceSeq parameter: $sinceSeqStr")
                }
            } else {
                null
            }
            val epoch = call.request.queryParameters["epoch"]

            val cursor = store.currentState()
            val currentEpoch = cursor.epoch
            val latestSeq = cursor.latestSeq

            val fullSyncRequired = sinceSeq == null ||
                epoch.isNullOrBlank() ||
                epoch != currentEpoch ||
                sinceSeq < 0 ||
                sinceSeq > latestSeq

            if (fullSyncRequired) {
                val allTxs = reader.fetchAllCanonicalTransactions()
                call.respond(
                    TransactionChangesResponse(
                        epoch = currentEpoch,
                        latestSeq = latestSeq,
                        fullSyncRequired = true,
                        upserted = allTxs.map { it.toDto() },
                        deletedGuids = emptyList(),
                    ),
                )
            } else {
                val (upsertedGuids, rawDeletedGuids) = store.changesSince(sinceSeq, latestSeq)
                val hydrated = reader.fetchCanonicalTransactionsByGuids(upsertedGuids)
                val foundGuids = hydrated.map { it.guid }.toSet()
                val missingGuids = upsertedGuids.filter { it !in foundGuids }
                val finalDeletedGuids = (rawDeletedGuids + missingGuids).distinct()

                call.respond(
                    TransactionChangesResponse(
                        epoch = currentEpoch,
                        latestSeq = latestSeq,
                        fullSyncRequired = false,
                        upserted = hydrated.map { it.toDto() },
                        deletedGuids = finalDeletedGuids,
                    ),
                )
            }
        }

        post("/api/transactions/sync/reset") {
            val store = syncStore ?: throw IllegalStateException("TransactionSyncStore is not configured.")
            val cursor = store.resetEpoch()
            call.respond(ResetSyncResponse(epoch = cursor.epoch, latestSeq = cursor.latestSeq))
        }

        post("/api/transactions/batch") {
            val req = call.receive<BatchTransactionsRequest>()
            if (req.transactions.isEmpty()) {
                call.respond(BatchTransactionsResponse(count = 0, txGuids = emptyList()))
                return@post
            }

            val defaultCurrencyGuid = try {
                reader.resolveCurrencyGuid("USD")
            } catch (_: Exception) {
                ""
            }

            val drafts = req.transactions.map { dto ->
                val txGuid = if (dto.guid.isNullOrBlank()) {
                    TransactionDraft.generateGuid()
                } else {
                    dto.guid
                }
                val currGuid = if (dto.currencyGuid.isNullOrBlank()) {
                    defaultCurrencyGuid
                } else {
                    dto.currencyGuid
                }
                val splits = dto.splits.map { splitDto ->
                    val sGuid = if (splitDto.guid.isNullOrBlank()) {
                        SplitDraft.generateGuid()
                    } else {
                        splitDto.guid
                    }
                    val valNum = splitDto.valueNum
                    val qtyNum = splitDto.quantityNum ?: valNum
                    SplitDraft(
                        guid = sGuid,
                        accountGuid = splitDto.accountGuid,
                        memo = splitDto.memo,
                        action = splitDto.action,
                        reconcileState = splitDto.reconcileState.ifBlank { "n" },
                        valueNum = valNum,
                        valueDenom = splitDto.valueDenom,
                        quantityNum = qtyNum,
                        quantityDenom = splitDto.quantityDenom,
                    )
                }
                TransactionDraft(
                    guid = txGuid,
                    currencyGuid = currGuid,
                    num = dto.num,
                    postDate = dto.postDate,
                    enterDate = dto.enterDate,
                    description = dto.description,
                    splits = splits,
                )
            }

            writer.commitBatch(drafts, reader)
            call.respond(
                BatchTransactionsResponse(
                    count = drafts.size,
                    txGuids = drafts.map { it.guid },
                ),
            )
        }

        put("/api/transactions/{guid}") {
            val guid = call.parameters["guid"]
                ?: throw IllegalArgumentException("Transaction GUID required")

            val dto = call.receive<TransactionDraftDto>()

            val defaultCurrencyGuid = try {
                reader.resolveCurrencyGuid("USD")
            } catch (_: Exception) {
                ""
            }

            val txGuid = if (dto.guid.isNullOrBlank()) {
                guid
            } else {
                dto.guid
            }

            if (txGuid != guid) {
                throw IllegalArgumentException("GUID in path and payload must match")
            }

            val currGuid = if (dto.currencyGuid.isNullOrBlank()) {
                defaultCurrencyGuid
            } else {
                dto.currencyGuid
            }

            val splits = dto.splits.map { splitDto ->
                val sGuid = if (splitDto.guid.isNullOrBlank()) {
                    SplitDraft.generateGuid()
                } else {
                    splitDto.guid
                }
                val valNum = splitDto.valueNum
                val qtyNum = splitDto.quantityNum ?: valNum
                SplitDraft(
                    guid = sGuid,
                    accountGuid = splitDto.accountGuid,
                    memo = splitDto.memo,
                    action = splitDto.action,
                    reconcileState = splitDto.reconcileState.ifBlank { "n" },
                    valueNum = valNum,
                    valueDenom = splitDto.valueDenom,
                    quantityNum = qtyNum,
                    quantityDenom = splitDto.quantityDenom,
                )
            }

            val draft = TransactionDraft(
                guid = txGuid,
                currencyGuid = currGuid,
                num = dto.num,
                postDate = dto.postDate,
                enterDate = dto.enterDate,
                description = dto.description,
                splits = splits,
            )

            writer.editTransaction(txGuid, draft, reader)

            val updatedDto = TransactionDraftDto(
                guid = draft.guid,
                currencyGuid = draft.currencyGuid,
                num = draft.num,
                postDate = draft.postDate,
                enterDate = draft.enterDate,
                description = draft.description,
                splits = draft.splits.map { split ->
                    SplitDraftDto(
                        guid = split.guid,
                        accountGuid = split.accountGuid,
                        memo = split.memo,
                        action = split.action,
                        reconcileState = split.reconcileState,
                        valueNum = split.valueNum,
                        valueDenom = split.valueDenom,
                        quantityNum = split.quantityNum,
                        quantityDenom = split.quantityDenom,
                    )
                },
            )

            call.respond(io.ktor.http.HttpStatusCode.OK, updatedDto)
        }

        delete("/api/transactions/{guid}") {
            val guid = call.parameters["guid"]
                ?: throw NotFoundException("Transaction GUID required")
            writer.deleteTransaction(guid, reader)
            call.respond(DeleteTransactionResponse(deleted = true, guid = guid))
        }

        get("/api/transactions/duplicates") {
            val cardAccountGuid = call.request.queryParameters["cardAccountGuid"] ?: ""
            val amountParam = call.request.queryParameters["amountCents"]
            val amountCents = if (amountParam == null) {
                0L
            } else {
                amountParam.toLongOrNull()
                    ?: throw IllegalArgumentException("Invalid amountCents '$amountParam'.")
            }
            val dateInput = call.request.queryParameters["date"] ?: ""

            val count = if (cardAccountGuid.isBlank() || dateInput.isBlank()) {
                0
            } else {
                val dateYYYYMMDD = dateInput.replace("-", "").trim()
                reader.findDuplicates(cardAccountGuid, amountCents, dateYYYYMMDD)
            }
            call.respond(DuplicateCheckResponse(count = count))
        }

        get("/api/history/index") {
            val index = reader.loadHistoryIndex()
            call.respond(index.toResponse())
        }

        // Staging Inbox API Endpoints
        get("/api/inbox/summary") {
            val enabled = effectiveConfig?.enabled ?: false
            val pollIntervalSeconds = effectiveConfig?.pollIntervalSeconds ?: 900L
            val counts = effectiveStore?.countsByStatus() ?: StatusCounts(0, 0, 0, 0, 0, 0)
            val latestRun = effectiveStore?.latestIntakeRun()
            val lastSyncAt = intakeService?.lastSyncAt ?: latestRun?.finishedAt
            val lastSyncError = intakeService?.lastSyncError ?: latestRun?.errorMessage
            val isSyncing = intakeService?.isSyncing ?: false

            call.respond(
                InboxSummaryResponse(
                    enabled = enabled,
                    pendingCount = counts.pending,
                    needsAttentionCount = counts.needsAttention,
                    unreviewedCount = counts.pending + counts.needsAttention,
                    approvedCount = counts.approved,
                    dismissedCount = counts.dismissed,
                    lastSyncAt = lastSyncAt,
                    lastSyncError = lastSyncError,
                    isSyncing = isSyncing,
                    pollIntervalSeconds = pollIntervalSeconds,
                ),
            )
        }

        get("/api/inbox") {
            val store = effectiveStore ?: throw NotFoundException("Inbox database not configured")
            val statusParam = call.request.queryParameters["status"] ?: "unreviewed"
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50).coerceAtLeast(
                0,
            )
            val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(
                0,
            )

            val filter = when (statusParam.lowercase()) {
                "pending" -> StatusFilter.PENDING
                "needs_attention" -> StatusFilter.NEEDS_ATTENTION
                "approved" -> StatusFilter.APPROVED
                "dismissed" -> StatusFilter.DISMISSED
                "all" -> StatusFilter.ALL
                else -> StatusFilter.UNREVIEWED
            }

            val (totalCount, candidates) = store.list(filter, limit = limit, offset = offset)
            val activeForMatching = store.listActiveForMatching()
            val windowDays = effectiveConfig?.fuzzyDuplicateWindowDays ?: 3
            val matcherConfigs = effectiveConfig?.accountMatchers ?: emptyList()

            val dtos = candidates.map { candidate ->
                val duplicates = if (candidate.amountCents != null && candidate.postDate != null) {
                    val txs = reader.fetchFuzzyDuplicates(
                        candidate.postDate,
                        candidate.amountCents,
                        windowDays,
                    )
                    detector.findLedgerDuplicates(candidate, txs, windowDays)
                } else {
                    emptyList()
                }
                val related = detector.findRelatedCandidates(
                    candidate,
                    activeForMatching,
                    windowDays,
                    matcherConfigs,
                )
                candidate.toSummaryDto(
                    matchedAccountName = resolveAccountName(
                        candidate.matchedAccountGuid,
                        matcherConfigs,
                        reader,
                    ),
                    duplicateMatches = duplicates,
                    relatedCandidates = related,
                )
            }

            call.respond(InboxCandidatesResponse(totalCount = totalCount, items = dtos))
        }

        get("/api/inbox/{id}") {
            val store = effectiveStore ?: throw NotFoundException("Inbox database not configured")
            val id = call.parameters["id"]?.toLongOrNull() ?: throw NotFoundException("Candidate ID required")
            val candidate = store.getById(id) ?: throw NotFoundException("Candidate $id not found")

            val activeForMatching = store.listActiveForMatching()
            val windowDays = effectiveConfig?.fuzzyDuplicateWindowDays ?: 3
            val matcherConfigs = effectiveConfig?.accountMatchers ?: emptyList()

            val duplicates = if (candidate.amountCents != null && candidate.postDate != null) {
                val txs = reader.fetchFuzzyDuplicates(
                    candidate.postDate,
                    candidate.amountCents,
                    windowDays,
                )
                detector.findLedgerDuplicates(candidate, txs, windowDays)
            } else {
                emptyList()
            }
            val related = detector.findRelatedCandidates(
                candidate,
                activeForMatching,
                windowDays,
                matcherConfigs,
            )

            val detailDto = candidate.toDetailDto(
                matchedAccountName = resolveAccountName(
                    candidate.matchedAccountGuid,
                    matcherConfigs,
                    reader,
                ),
                duplicateMatches = duplicates,
                relatedCandidates = related,
            )

            call.respond(detailDto)
        }

        post("/api/inbox/sync") {
            val service = intakeService
            val cfg = effectiveConfig
            if (cfg?.enabled != true || service == null) {
                throw IntakeDisabledException("Email intake is disabled in configuration")
            }
            val res = service.syncOnce(IntakeTrigger.MANUAL)
            call.respond(
                InboxSyncResultDto(
                    fetched = res.fetched,
                    inserted = res.inserted,
                    duplicatesSkipped = res.duplicatesSkipped,
                    parseFailed = res.parseFailed,
                    deletedFromRelay = res.deletedFromRelay,
                    errorMessage = res.errorMessage,
                ),
            )
        }

        post("/api/inbox/{id}/approve") {
            val store = effectiveStore ?: throw NotFoundException("Inbox database not configured")
            val id = call.parameters["id"]?.toLongOrNull() ?: throw NotFoundException("Candidate ID required")
            val req = call.receive<InboxApproveRequest>()

            val existing = store.getById(id) ?: throw NotFoundException("Candidate $id not found")
            val txGuidToUse = if (!req.transaction.guid.isNullOrBlank()) {
                req.transaction.guid
            } else if (!existing.pendingLedgerTxGuid.isNullOrBlank()) {
                existing.pendingLedgerTxGuid
            } else {
                TransactionDraft.generateGuid()
            }

            val (approvingCandidate, priorStatus) = store.beginApprovingWithPriorStatus(
                id,
                txGuidToUse,
            )
            val finalGuid = approvingCandidate.pendingLedgerTxGuid ?: txGuidToUse

            val defaultCurrencyGuid = try {
                reader.resolveCurrencyGuid("USD")
            } catch (_: Exception) {
                ""
            }
            val currGuid = if (req.transaction.currencyGuid.isNullOrBlank()) {
                defaultCurrencyGuid
            } else {
                req.transaction.currencyGuid
            }

            val splits = req.transaction.splits.map { splitDto ->
                val sGuid = if (splitDto.guid.isNullOrBlank()) {
                    SplitDraft.generateGuid()
                } else {
                    splitDto.guid
                }
                val valNum = splitDto.valueNum
                val qtyNum = splitDto.quantityNum ?: valNum
                SplitDraft(
                    guid = sGuid,
                    accountGuid = splitDto.accountGuid,
                    memo = splitDto.memo,
                    action = splitDto.action,
                    reconcileState = splitDto.reconcileState.ifBlank { "n" },
                    valueNum = valNum,
                    valueDenom = splitDto.valueDenom,
                    quantityNum = qtyNum,
                    quantityDenom = splitDto.quantityDenom,
                )
            }

            val draft = TransactionDraft(
                guid = finalGuid,
                currencyGuid = currGuid,
                num = req.transaction.num,
                postDate = req.transaction.postDate,
                enterDate = req.transaction.enterDate,
                description = req.transaction.description,
                splits = splits,
            )

            try {
                writer.commitTransaction(draft, reader)
            } catch (e: DuplicateGuidConflictException) {
                // Already committed from prior attempt
            } catch (e: InvalidTransactionException) {
                store.revertApproving(id, priorStatus, clearPendingGuid = true)
                throw e
            } catch (e: NotFoundException) {
                store.revertApproving(id, priorStatus, clearPendingGuid = true)
                throw e
            } catch (e: InvalidAccountException) {
                store.revertApproving(id, priorStatus, clearPendingGuid = true)
                throw e
            } catch (e: IllegalArgumentException) {
                store.revertApproving(id, priorStatus, clearPendingGuid = true)
                throw e
            } catch (e: DatabaseLockedException) {
                store.revertApproving(id, priorStatus, clearPendingGuid = false)
                throw e
            } catch (e: Throwable) {
                store.revertApproving(id, priorStatus, clearPendingGuid = false)
                throw e
            }

            val now = Instant.now().toString()
            val actuallyDismissed = store.markApproved(id, finalGuid, now, req.dismissCandidateIds)

            val updatedCandidate = store.getById(id)!!
            val activeForMatching = store.listActiveForMatching()
            val windowDays = effectiveConfig?.fuzzyDuplicateWindowDays ?: 3
            val matcherConfigs = effectiveConfig?.accountMatchers ?: emptyList()

            val detailDto = updatedCandidate.toDetailDto(
                matchedAccountName = resolveAccountName(
                    updatedCandidate.matchedAccountGuid,
                    matcherConfigs,
                    reader,
                ),
                duplicateMatches = emptyList(),
                relatedCandidates = detector.findRelatedCandidates(
                    updatedCandidate,
                    activeForMatching,
                    windowDays,
                    matcherConfigs,
                ),
            )

            call.respond(
                InboxApproveResponse(
                    candidate = detailDto,
                    ledgerTxGuid = finalGuid,
                    dismissedCandidateIds = actuallyDismissed,
                ),
            )
        }

        post("/api/inbox/{id}/dismiss") {
            val store = effectiveStore ?: throw NotFoundException("Inbox store not configured")
            val id = call.parameters["id"]?.toLongOrNull() ?: throw NotFoundException("Candidate ID required")
            val req = try {
                call.receiveNullable<InboxDismissRequest>()
            } catch (_: Exception) {
                null
            }
            val reasonStr = req?.reason ?: "manual"
            val dismissReason = DismissReason.fromValue(reasonStr) ?: DismissReason.MANUAL

            store.markDismissed(id, dismissReason)

            val updatedCandidate = store.getById(id)!!
            val activeForMatching = store.listActiveForMatching()
            val windowDays = effectiveConfig?.fuzzyDuplicateWindowDays ?: 3
            val matcherConfigs = effectiveConfig?.accountMatchers ?: emptyList()

            val detailDto = updatedCandidate.toDetailDto(
                matchedAccountName = resolveAccountName(
                    updatedCandidate.matchedAccountGuid,
                    matcherConfigs,
                    reader,
                ),
                duplicateMatches = emptyList(),
                relatedCandidates = detector.findRelatedCandidates(
                    updatedCandidate,
                    activeForMatching,
                    windowDays,
                    matcherConfigs,
                ),
            )

            call.respond(detailDto)
        }

        post("/api/inbox/{id}/reparse") {
            val store = effectiveStore ?: throw NotFoundException("Inbox store not configured")
            val id = call.parameters["id"]?.toLongOrNull() ?: throw NotFoundException("Candidate ID required")

            val updatedCandidate = if (intakeService != null) {
                intakeService.reparseCandidate(id)
            } else {
                val candidate = store.getById(id) ?: throw NotFoundException("Candidate $id not found")
                if (candidate.status != CandidateStatus.PENDING && candidate.status != CandidateStatus.NEEDS_ATTENTION) {
                    throw InvalidCandidateStateException(
                        "Cannot re-parse candidate $id in status ${candidate.status.value}",
                    )
                }
                val localPipeline =
                    EmailParserPipeline(matchers = effectiveConfig?.accountMatchers ?: emptyList())
                val outcome = localPipeline.process(
                    candidate.toRawEmail(),
                    reader.loadHistoryIndex(),
                )
                store.updateParsedFields(id, outcome)
                store.getById(id)!!
            }

            val activeForMatching = store.listActiveForMatching()
            val windowDays = effectiveConfig?.fuzzyDuplicateWindowDays ?: 3
            val matcherConfigs = effectiveConfig?.accountMatchers ?: emptyList()

            val duplicates = if (updatedCandidate.amountCents != null && updatedCandidate.postDate != null) {
                val txs = reader.fetchFuzzyDuplicates(
                    updatedCandidate.postDate,
                    updatedCandidate.amountCents,
                    windowDays,
                )
                detector.findLedgerDuplicates(updatedCandidate, txs, windowDays)
            } else {
                emptyList()
            }
            val related = detector.findRelatedCandidates(
                updatedCandidate,
                activeForMatching,
                windowDays,
                matcherConfigs,
            )

            val detailDto = updatedCandidate.toDetailDto(
                matchedAccountName = resolveAccountName(
                    updatedCandidate.matchedAccountGuid,
                    matcherConfigs,
                    reader,
                ),
                duplicateMatches = duplicates,
                relatedCandidates = related,
            )

            call.respond(detailDto)
        }
    }
}
