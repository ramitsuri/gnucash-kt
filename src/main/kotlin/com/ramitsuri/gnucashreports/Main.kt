package com.ramitsuri.gnucashreports

import com.ramitsuri.gnucashreports.extract.sqlite.SqliteExtractor
import com.ramitsuri.gnucashreports.generator.CurrentBalancesGenerator
import com.ramitsuri.gnucashreports.generator.InfoGenerator
import com.ramitsuri.gnucashreports.generator.NetWorthReportGenerator
import com.ramitsuri.gnucashreports.generator.NormalReportGenerator
import com.ramitsuri.gnucashreports.generator.SavingsRateReportGenerator
import com.ramitsuri.gnucashreports.model.Account
import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.model.report.MonthYear
import com.ramitsuri.gnucashreports.model.report.TransactionsByMonthYear
import com.ramitsuri.gnucashreports.utils.CumulativeDeterminer
import com.ramitsuri.gnucashreports.utils.minus
import com.ramitsuri.gnucashreports.writer.ClientConfigWriter
import com.ramitsuri.gnucashreports.writer.TransactionsWriter
import com.ramitsuri.gnucashreports.writer.file.FileClientConfigWriter
import com.ramitsuri.gnucashreports.writer.file.FileCurrentBalancesWriter
import com.ramitsuri.gnucashreports.writer.file.FileInfoWriter
import com.ramitsuri.gnucashreports.writer.file.FileReportWriter
import com.ramitsuri.gnucashreports.writer.file.FileTransactionsWriter
import java.io.File
import java.math.BigDecimal
import kotlinx.datetime.Clock
import kotlinx.datetime.DateTimePeriod
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json

fun main(args: Array<String>) {
    if (args.firstOrNull() == "server") {
        com.ramitsuri.gnucashreports.api.startServer()
    } else {
        val config = File("input/config.json")
            .readText()
            .let { Json.decodeFromString<Config>(it) }
        generateReports(config)
    }
}

fun generateReports(config: Config, sinceOverride: MonthYear? = null, fullRegen: Boolean = false) {
    val json = getJson()
    val cumulativeDeterminer = CumulativeDeterminer(
        expensesRootAccount = config.expenseRootAccount,
        incomeRootAccount = config.incomeRootAccount,
        assetsRootAccount = config.assetsRootAccount,
        liabilitiesRootAccount = config.liabilitiesRootAccount,
    )
    val outputSince = when {
        fullRegen -> MonthYear(year = 1970, month = Month.JANUARY)
        sinceOverride != null -> sinceOverride
        else -> getStartingMonthYear(recent = config.recentTransactionsOnly)
    }
    // Extract full history for incremental server regeneration so cumulative totals
    // and earlier months in the affected year are never truncated or reset to zero.
    val extractSince = if (fullRegen || sinceOverride != null) {
        MonthYear(year = 1970, month = Month.JANUARY)
    } else {
        outputSince
    }
    run(
        config = config,
        extractSince = extractSince,
        outputSince = outputSince,
        clearEmptyOverrideMonth = sinceOverride != null && !fullRegen,
        normalReportGenerator = NormalReportGenerator(
            reportWriter = FileReportWriter(
                basePath = "output/reports",
                json = json,
            ),
            cumulativeDeterminer = cumulativeDeterminer,
        ),
        netWorthReportGenerator = NetWorthReportGenerator(
            reportWriter = FileReportWriter(
                basePath = "output/reports",
                json = json,
            ),
        ),
        savingsRateReportGenerator = SavingsRateReportGenerator(
            reportWriter = FileReportWriter(
                basePath = "output/reports",
                json = json,
            ),
        ),
        transactionsWriter = FileTransactionsWriter(
            basePath = "output/transactions",
            json = json,
        ),
        currentBalancesGenerator = CurrentBalancesGenerator(
            writer = FileCurrentBalancesWriter(
                basePath = "output/current_balances",
                json = json,
            ),
            cumulativeDeterminer = cumulativeDeterminer,
        ),
        infoGenerator = InfoGenerator(
            infoWriter = FileInfoWriter(
                basePath = "output",
                json = json,
            ),
        ),
        clientConfigWriter = FileClientConfigWriter(
            basePath = "output",
            json = json,
        ),
        cumulativeDeterminer = cumulativeDeterminer,
    )
}

private fun getJson() = Json {
    prettyPrint = true
    allowStructuredMapKeys = true
}

@Suppress("ReplaceGetOrSet")
internal fun run(
    config: Config,
    extractSince: MonthYear,
    outputSince: MonthYear,
    clearEmptyOverrideMonth: Boolean,
    transactionsWriter: TransactionsWriter,
    normalReportGenerator: NormalReportGenerator,
    netWorthReportGenerator: NetWorthReportGenerator,
    savingsRateReportGenerator: SavingsRateReportGenerator,
    currentBalancesGenerator: CurrentBalancesGenerator,
    infoGenerator: InfoGenerator,
    clientConfigWriter: ClientConfigWriter,
    cumulativeDeterminer: CumulativeDeterminer,
) {
    SqliteExtractor()
        .extract(since = extractSince, gnuCashFile = File(config.file))
        .let { result ->
            val leafAccounts = getLeafAccounts(result.accounts)

            val leafAccountFullNameToWithCumulativeTotals =
                mutableMapOf<String, Map<MonthYear, BigDecimal>>()
            val leafAccountFullNameToWithoutCumulativeTotals =
                mutableMapOf<String, Map<MonthYear, BigDecimal>>()
            val writtenTransactionMonths = mutableSetOf<MonthYear>()
            // Process transactions from [extractSince] so cumulative balances stay accurate,
            // while only rewriting outputs for years/months >= [outputSince].
            result.transactions
                .groupBy { it.date.year }
                .toSortedMap()
                .forEach { (year, transactionsForYear) ->
                    transactionsForYear
                        .groupBy { it.date.month }
                        .toSortedMap()
                        .forEach { (month, transactionsForMonth) ->
                            // Transaction splits for leaf accounts
                            val splitsForMonth = transactionsForMonth.flatMap { it.splits }
                            val monthYear = MonthYear(month, year)
                            leafAccounts.map { leafAccount ->
                                val accountTotalForMonth = splitsForMonth
                                    .filter { it.accountId == leafAccount.id }
                                    .sumOf { it.amount }

                                // Put cumulative total
                                val accountTotalsCumulative =
                                    (
                                        leafAccountFullNameToWithCumulativeTotals
                                            .get(leafAccount.fullName) ?: mapOf()
                                        )
                                        .toMutableMap()
                                val cumulativeTotalForMonth =
                                    accountTotalsCumulative.getPreviousTotal(
                                        monthYear,
                                        extractSince,
                                    ).plus(accountTotalForMonth)
                                accountTotalsCumulative[monthYear] = cumulativeTotalForMonth
                                leafAccountFullNameToWithCumulativeTotals[leafAccount.fullName] =
                                    accountTotalsCumulative

                                // Put without cumulative total
                                val accountTotals =
                                    (
                                        leafAccountFullNameToWithoutCumulativeTotals
                                            .get(leafAccount.fullName) ?: mapOf()
                                        )
                                        .toMutableMap()
                                accountTotals[monthYear] = accountTotalForMonth
                                leafAccountFullNameToWithoutCumulativeTotals[leafAccount.fullName] =
                                    accountTotals
                            }

                            if (monthYear >= outputSince) {
                                writtenTransactionMonths.add(monthYear)
                                TransactionsByMonthYear(
                                    monthYear = monthYear,
                                    transactions = transactionsForMonth,
                                ).let {
                                    transactionsWriter.write(it)
                                }
                            }
                        }
                    if (year >= outputSince.year) {
                        config.reports
                            .map { reportConfig ->
                                when (reportConfig) {
                                    is Config.Report.Normal -> {
                                        val isCumulative = reportConfig.withCumulativeBalance
                                            ?: cumulativeDeterminer
                                                .isAccountTypeCumulative(reportConfig.accountType)
                                        normalReportGenerator.generate(
                                            accounts = result.accounts,
                                            leafAccountFullNameToTotalsMap = if (isCumulative) {
                                                leafAccountFullNameToWithCumulativeTotals
                                            } else {
                                                leafAccountFullNameToWithoutCumulativeTotals
                                            },
                                            reportConfig = reportConfig,
                                            year = year,
                                        )
                                    }

                                    is Config.Report.NetWorth -> {
                                        netWorthReportGenerator.generate(
                                            leafAccountFullNameToTotalsMap =
                                            leafAccountFullNameToWithCumulativeTotals,
                                            assetsRootAccount = config.assetsRootAccount,
                                            liabilitiesRootAccount = config.liabilitiesRootAccount,
                                            year = year,
                                        )
                                    }

                                    is Config.Report.SavingsRate -> {
                                        savingsRateReportGenerator.generate(
                                            leafAccountFullNameToTotalsMap =
                                            leafAccountFullNameToWithoutCumulativeTotals,
                                            expensesWithoutTaxesFilter =
                                            reportConfig.expensesFilter,
                                            taxesFilter = reportConfig.taxesFilter,
                                            incomeFilter = reportConfig.incomeFilter,
                                            expensesRootAccount = config.expenseRootAccount,
                                            incomeRootAccount = config.incomeRootAccount,
                                            year = year,
                                        )
                                    }
                                }
                            }
                    }
                }
            if (clearEmptyOverrideMonth) {
                val monthFileName = outputSince.month.ordinal.plus(1).toString().padStart(2, '0')
                val yearDir = File("output/transactions/${outputSince.year}")
                val existingMonthFiles = yearDir.listFiles { _, name -> name.endsWith(".json") }
                    ?: emptyArray()
                for (file in existingMonthFiles) {
                    val monthNum = file.nameWithoutExtension.toIntOrNull() ?: continue
                    if (monthNum in 1..12) {
                        val monthYear = MonthYear(
                            month = Month.of(monthNum),
                            year = outputSince.year,
                        )
                        if (monthYear >= outputSince && monthYear !in writtenTransactionMonths) {
                            transactionsWriter.write(
                                TransactionsByMonthYear(
                                    monthYear = monthYear,
                                    transactions = emptyList(),
                                ),
                            )
                        }
                    }
                }
                val overrideFile = File(yearDir, "$monthFileName.json")
                if (overrideFile.exists() && outputSince !in writtenTransactionMonths) {
                    transactionsWriter.write(
                        TransactionsByMonthYear(
                            monthYear = outputSince,
                            transactions = emptyList(),
                        ),
                    )
                }
            }
            currentBalancesGenerator.generate(
                txGroupConfig = config.txGroupConfig,
                transactions = result.transactions,
                accountBalancesConfig = config.accountBalances,
                leafAccountFullNameToCumulativeTotalsMap =
                leafAccountFullNameToWithCumulativeTotals,
                leafAccountFullNameToWithoutCumulativeTotalsMap =
                leafAccountFullNameToWithoutCumulativeTotals,
            )
        }
    infoGenerator.generate(config.file)
    clientConfigWriter.write(config.clientConfig)
}

private fun getStartingMonthYear(
    recent: Boolean,
    clock: Clock = Clock.System,
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): MonthYear {
    val year = if (recent) {
        val now = MonthYear.now(clock, timeZone)
        val threeMonthsAgo = now.minus(DateTimePeriod(months = 3))
        minOf(now.year, threeMonthsAgo.year)
    } else {
        2019
    }
    return MonthYear(year = year, month = Month.JANUARY)
}

/**
 * Gets the total of previous MonthYear as long as previous MonthYear is more than [oldestMonthYear]
 *
 * If the MonthYears are not continuous in the map, then it'll iterate the map until it finds the
 * first MonthYear that is older than [monthYear] that has a total
 */
private fun Map<MonthYear, BigDecimal>.getPreviousTotal(
    monthYear: MonthYear,
    oldestMonthYear: MonthYear,
): BigDecimal {
    var previous = monthYear.previous()
    var total = BigDecimal.ZERO
    while (previous >= oldestMonthYear) {
        val previousTotal = this[previous]
        if (previousTotal != null) {
            total = total.plus(previousTotal)
            break
        }
        previous = previous.previous()
    }
    return total
}

private fun getLeafAccounts(accounts: List<Account>): List<Account> {
    val accountIdsThatAreParents = accounts
        .map { it.parentId }
        .distinct()

    return accounts
        .filter { it.id !in accountIdsThatAreParents }
}
