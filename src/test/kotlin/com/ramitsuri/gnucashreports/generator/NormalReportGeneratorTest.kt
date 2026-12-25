package com.ramitsuri.gnucashreports.generator

import com.ramitsuri.gnucashreports.model.Account
import com.ramitsuri.gnucashreports.model.AccountType
import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.model.report.MonthYear
import com.ramitsuri.gnucashreports.model.report.ReportsByYear
import com.ramitsuri.gnucashreports.utils.CumulativeDeterminer
import com.ramitsuri.gnucashreports.writer.ReportWriter
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.datetime.Month

class NormalReportGeneratorTest {

    private val cumulativeDeterminer = CumulativeDeterminer(
        expensesRootAccount = "Expenses",
        incomeRootAccount = "Income",
        assetsRootAccount = "Assets",
        liabilitiesRootAccount = "Liabilities",
    )

    private fun generateReport(
        accountType: AccountType,
        reportName: String,
        fullName: String,
        withCumulativeBalance: Boolean?,
    ): ReportsByYear {
        var written: ReportsByYear? = null
        val generator = NormalReportGenerator(
            reportWriter = object : ReportWriter {
                override fun write(reports: ReportsByYear) {
                    written = reports
                }
            },
            cumulativeDeterminer = cumulativeDeterminer,
        )

        val account = Account(
            id = "acc-1",
            name = fullName.substringAfterLast(":"),
            fullName = fullName,
            type = accountType,
            parentId = "root",
        )
        val totals = mapOf(
            fullName to mapOf(
                MonthYear(month = Month.JANUARY, year = 2026) to BigDecimal("100.00"),
            ),
        )
        val config = Config.Report.Normal(
            accountType = accountType,
            reportName = reportName,
            withCumulativeBalance = withCumulativeBalance,
        )

        generator.generate(
            accounts = listOf(account),
            leafAccountFullNameToTotalsMap = totals,
            reportConfig = config,
            year = 2026,
        )

        return requireNotNull(written)
    }

    @Test
    fun explicitFalseOverridesCumulativeAccountType() {
        val result = generateReport(
            accountType = AccountType.ASSET,
            reportName = "Savings",
            fullName = "Assets:Savings:Contribution",
            withCumulativeBalance = false,
        )

        assertEquals("Savings", result.reports.single().name)
        assertFalse(result.reports.single().withCumulativeBalance)
    }

    @Test
    fun explicitTrueOverridesFlowAccountType() {
        val result = generateReport(
            accountType = AccountType.EXPENSE,
            reportName = "Cumulative Expenses",
            fullName = "Expenses:Food",
            withCumulativeBalance = true,
        )

        assertEquals("Cumulative Expenses", result.reports.single().name)
        assertTrue(result.reports.single().withCumulativeBalance)
    }

    @Test
    fun nullFallsBackToAccountTypeDefault() {
        val expenses = generateReport(
            accountType = AccountType.EXPENSE,
            reportName = "Expenses",
            fullName = "Expenses:Food",
            withCumulativeBalance = null,
        )
        val income = generateReport(
            accountType = AccountType.INCOME,
            reportName = "Income",
            fullName = "Income:Salary",
            withCumulativeBalance = null,
        )
        val assets = generateReport(
            accountType = AccountType.ASSET,
            reportName = "Assets",
            fullName = "Assets:Checking",
            withCumulativeBalance = null,
        )
        val liabilities = generateReport(
            accountType = AccountType.LIABILITY,
            reportName = "Liabilities",
            fullName = "Liabilities:Credit Card",
            withCumulativeBalance = null,
        )

        assertFalse(expenses.reports.single().withCumulativeBalance)
        assertFalse(income.reports.single().withCumulativeBalance)
        assertTrue(assets.reports.single().withCumulativeBalance)
        assertTrue(liabilities.reports.single().withCumulativeBalance)
    }
}
