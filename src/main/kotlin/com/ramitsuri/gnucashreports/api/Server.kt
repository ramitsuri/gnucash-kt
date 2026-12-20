package com.ramitsuri.gnucashreports.api

import com.ramitsuri.gnucashreports.ledger.BackupManager
import com.ramitsuri.gnucashreports.ledger.DatabaseLockedException
import com.ramitsuri.gnucashreports.ledger.DateNormalization
import com.ramitsuri.gnucashreports.ledger.LedgerReader
import com.ramitsuri.gnucashreports.ledger.LedgerWriter
import com.ramitsuri.gnucashreports.ledger.LockState
import com.ramitsuri.gnucashreports.ledger.NotFoundException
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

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

    val integrity = reader.verifyLedgerIntegrity()
    println(
        "Ledger integrity on startup: healthy=${integrity.isHealthy}, " +
            "totalTx=${integrity.totalTransactions}, " +
            "unbalanced=${integrity.unbalancedTransactions}, " +
            "singleSplits=${integrity.singleSplitTransactions}",
    )

    embeddedServer(CIO, host = host, port = port) {
        apiModule(config, reader, writer, reportRegenerator)
    }.start(wait = true)
}

fun Application.apiModule(
    config: Config,
    reader: LedgerReader,
    writer: LedgerWriter,
    reportRegenerator: ReportRegenerator,
) {
    install(ContentNegotiation) {
        json(
            Json {
                prettyPrint = true
                isLenient = true
                ignoreUnknownKeys = true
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
            when (val lockState = reader.checkLock()) {
                is LockState.Locked -> throw DatabaseLockedException(
                    lockState.hostname,
                    lockState.pid,
                )
                is LockState.Stale -> reader.clearStaleLock()
                is LockState.Unlocked -> {}
            }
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
            reportRegenerator.runNow()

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
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 250
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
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
            val amountCents = call.request.queryParameters["amountCents"]?.toLongOrNull() ?: 0L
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
    }
}
