@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.api

import com.ramitsuri.gnucashreports.intake.IntakeDisabledException
import com.ramitsuri.gnucashreports.intake.InvalidCandidateStateException
import com.ramitsuri.gnucashreports.ledger.AccountNotEmptyException
import com.ramitsuri.gnucashreports.ledger.CycleDetectedException
import com.ramitsuri.gnucashreports.ledger.DatabaseLockedException
import com.ramitsuri.gnucashreports.ledger.DuplicateAccountException
import com.ramitsuri.gnucashreports.ledger.DuplicateGuidConflictException
import com.ramitsuri.gnucashreports.ledger.InvalidAccountException
import com.ramitsuri.gnucashreports.ledger.InvalidTransactionException
import com.ramitsuri.gnucashreports.ledger.LedgerIntegrityFailedException
import com.ramitsuri.gnucashreports.ledger.NotFoundException
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable

@Serializable
data class ErrorResponse(
    val error: String,
    val message: String,
)

fun StatusPagesConfig.configureApiStatusPages() {
    exception<InvalidTransactionException> { call, cause ->
        val code = if (cause.message?.contains("not balanced", ignoreCase = true) == true) {
            "UNBALANCED_TRANSACTION"
        } else {
            "INVALID_INPUT"
        }
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(error = code, message = cause.message ?: "Invalid input"),
        )
    }
    exception<IllegalArgumentException> { call, cause ->
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(error = "INVALID_INPUT", message = cause.message ?: "Invalid argument"),
        )
    }
    exception<NotFoundException> { call, cause ->
        call.respond(
            HttpStatusCode.NotFound,
            ErrorResponse(error = "NOT_FOUND", message = cause.message ?: "Not found"),
        )
    }
    exception<IntakeDisabledException> { call, cause ->
        call.respond(
            HttpStatusCode.Conflict,
            ErrorResponse(
                error = "INTAKE_DISABLED",
                message = cause.message ?: "Email intake is disabled",
            ),
        )
    }
    exception<InvalidCandidateStateException> { call, cause ->
        call.respond(
            HttpStatusCode.Conflict,
            ErrorResponse(
                error = "INVALID_CANDIDATE_STATE",
                message = cause.message ?: "Invalid candidate state",
            ),
        )
    }
    exception<DatabaseLockedException> { call, cause ->
        call.respond(
            HttpStatusCode.Conflict,
            ErrorResponse(error = "DATABASE_LOCKED", message = cause.message ?: "Database locked"),
        )
    }
    exception<DuplicateGuidConflictException> { call, cause ->
        call.respond(
            HttpStatusCode.Conflict,
            ErrorResponse(
                error = "DUPLICATE_GUID",
                message = cause.message ?: "Duplicate GUID conflict",
            ),
        )
    }
    exception<InvalidAccountException> { call, cause ->
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(error = "INVALID_INPUT", message = cause.message ?: "Invalid input"),
        )
    }
    exception<DuplicateAccountException> { call, cause ->
        call.respond(
            HttpStatusCode.Conflict,
            ErrorResponse(
                error = "DUPLICATE_ACCOUNT",
                message = cause.message ?: "Account already exists",
            ),
        )
    }
    exception<CycleDetectedException> { call, cause ->
        call.respond(
            HttpStatusCode.BadRequest,
            ErrorResponse(
                error = "CYCLE_DETECTED",
                message = cause.message ?: "Cycle detected in hierarchy",
            ),
        )
    }
    exception<AccountNotEmptyException> { call, cause ->
        call.respond(
            HttpStatusCode.Conflict,
            ErrorResponse(
                error = "ACCOUNT_NOT_EMPTY",
                message = cause.message ?: "Account is not empty",
            ),
        )
    }
    exception<LedgerIntegrityFailedException> { call, cause ->
        call.respond(
            HttpStatusCode.InternalServerError,
            ErrorResponse(
                error = "INTEGRITY_FAILED",
                message = cause.message ?: "Integrity check failed",
            ),
        )
    }
    exception<Throwable> { call, cause ->
        call.respond(
            HttpStatusCode.InternalServerError,
            ErrorResponse(error = "DATABASE_ERROR", message = cause.message ?: "Internal error"),
        )
    }
}
