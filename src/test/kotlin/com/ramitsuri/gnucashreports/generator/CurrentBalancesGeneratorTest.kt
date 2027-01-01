package com.ramitsuri.gnucashreports.generator

import com.ramitsuri.gnucashreports.model.CurrentBalance
import com.ramitsuri.gnucashreports.model.Transaction
import com.ramitsuri.gnucashreports.model.TransactionSplit
import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.model.report.MonthYear
import com.ramitsuri.gnucashreports.utils.CumulativeDeterminer
import com.ramitsuri.gnucashreports.writer.CurrentBalancesWriter
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

class CurrentBalancesGeneratorTest {

    private val fixedClock = object : Clock {
        override fun now(): Instant = Instant.parse("2026-12-21T12:00:00Z")
    }

    private val cumulativeDeterminer = CumulativeDeterminer(
        expensesRootAccount = "Expenses",
        incomeRootAccount = "Income",
        assetsRootAccount = "Assets",
        liabilitiesRootAccount = "Liabilities",
    )

    @Test
    fun forwardsAnnualTargetOnlyForConfiguredAccountBalances() {
        var writtenBalances: List<CurrentBalance> = emptyList()
        val generator = CurrentBalancesGenerator(
            writer = object : CurrentBalancesWriter {
                override fun write(currentBalances: List<CurrentBalance>) {
                    writtenBalances = currentBalances
                }
            },
            cumulativeDeterminer = cumulativeDeterminer,
            clock = fixedClock,
            timeZone = TimeZone.UTC,
        )

        val currentMonth = MonthYear(month = Month.DECEMBER, year = 2026)
        val txGroupConfig = Config.TxGroupConfig(
            daysInPastToInclude = 90,
            txGroups = listOf(
                Config.TxGroupConfig.TxGroup(
                    identifier = "ITA2026",
                    displayName = "Italy",
                    groupName = "Travel",
                ),
            ),
        )
        val transactions = listOf(
            Transaction(
                id = "tx-1",
                date = LocalDate(2026, 12, 10),
                description = "Flight",
                num = "ITA2026",
                splits = listOf(
                    TransactionSplit(
                        accountId = "cc-1",
                        accountName = "Liabilities:Credit Card:BOA",
                        amount = BigDecimal("-850.00"),
                    ),
                    TransactionSplit(
                        accountId = "exp-1",
                        accountName = "Expenses:Travel",
                        amount = BigDecimal("850.00"),
                    ),
                ),
            ),
        )
        val accountBalancesConfig = listOf(
            Config.AccountBalance(
                accountNames = listOf("Assets:Current Assets:Checking"),
                displayName = "Checking",
                groupName = "Cash",
                balanceType = Config.AccountBalance.BalanceType.CURRENT_MONTH,
            ),
            Config.AccountBalance(
                accountNames = listOf("Liabilities:Credit Card:BOA"),
                displayName = "BoA",
                groupName = "Credit Cards",
                balanceType = Config.AccountBalance.BalanceType.CURRENT_MONTH,
            ),
            Config.AccountBalance(
                accountNames = listOf("Assets:Investments:Spouse Retirement:401K:Contribution"),
                displayName = "401K Jess",
                groupName = "Retirement",
                balanceType = Config.AccountBalance.BalanceType.CURRENT_YEAR,
                annualTarget = BigDecimal("23500"),
            ),
            Config.AccountBalance(
                accountNames = listOf(
                    "Assets:Current Assets:HSA (Spouse):Contribution",
                    "Assets:Current Assets:HSA (Spouse):Employer",
                ),
                displayName = "HSA Jess",
                groupName = "Retirement",
                balanceType = Config.AccountBalance.BalanceType.CURRENT_YEAR,
                annualTarget = BigDecimal("8550"),
            ),
        )

        generator.generate(
            txGroupConfig = txGroupConfig,
            transactions = transactions,
            accountBalancesConfig = accountBalancesConfig,
            leafAccountFullNameToCumulativeTotalsMap = mapOf(
                "Assets:Current Assets:Checking" to mapOf(currentMonth to BigDecimal("5420.15")),
                "Liabilities:Credit Card:BOA" to mapOf(currentMonth to BigDecimal("-850.00")),
            ),
            leafAccountFullNameToWithoutCumulativeTotalsMap = mapOf(
                "Assets:Investments:Spouse Retirement:401K:Contribution" to mapOf(
                    currentMonth to BigDecimal("12000.00"),
                ),
                "Assets:Current Assets:HSA (Spouse):Contribution" to mapOf(
                    currentMonth to BigDecimal("4000.00"),
                ),
                "Assets:Current Assets:HSA (Spouse):Employer" to mapOf(
                    currentMonth to BigDecimal("1000.00"),
                ),
            ),
        )

        val byName = writtenBalances.associateBy { it.name }
        assertEquals(BigDecimal("850.00"), byName.getValue("Italy").balance)
        assertNull(byName.getValue("Italy").annualTarget)

        assertEquals(BigDecimal("5420.15"), byName.getValue("Checking").balance)
        assertNull(byName.getValue("Checking").annualTarget)

        assertEquals(BigDecimal("850.00"), byName.getValue("BoA").balance)
        assertNull(byName.getValue("BoA").annualTarget)

        assertEquals(BigDecimal("12000.00"), byName.getValue("401K Jess").balance)
        assertEquals(BigDecimal("23500"), byName.getValue("401K Jess").annualTarget)

        assertEquals(BigDecimal("5000.00"), byName.getValue("HSA Jess").balance)
        assertEquals(BigDecimal("8550"), byName.getValue("HSA Jess").annualTarget)

        val json = Json {
            prettyPrint = true
            allowStructuredMapKeys = true
        }
        val encoded = json.encodeToString(
            ListSerializer(CurrentBalance.serializer()),
            listOf(byName.getValue("Checking"), byName.getValue("401K Jess")),
        )
        assertTrue(encoded.contains(""""annual_target": "23500""""))
        assertFalse(encoded.substringBefore("401K Jess").contains("annual_target"))
    }

    @Test
    fun cumulativeCurrentMonthFallsBackToMostRecentPriorMonth() {
        var writtenBalances: List<CurrentBalance> = emptyList()
        val januaryClock = object : Clock {
            override fun now(): Instant = Instant.parse("2027-01-01T02:25:00Z")
        }
        val generator = CurrentBalancesGenerator(
            writer = object : CurrentBalancesWriter {
                override fun write(currentBalances: List<CurrentBalance>) {
                    writtenBalances = currentBalances
                }
            },
            cumulativeDeterminer = cumulativeDeterminer,
            clock = januaryClock,
            timeZone = TimeZone.UTC,
        )

        val nov2026 = MonthYear(month = Month.NOVEMBER, year = 2026)
        val dec2026 = MonthYear(month = Month.DECEMBER, year = 2026)
        val feb2027 = MonthYear(month = Month.FEBRUARY, year = 2027)

        generator.generate(
            txGroupConfig = Config.TxGroupConfig(daysInPastToInclude = 90, txGroups = emptyList()),
            transactions = emptyList(),
            accountBalancesConfig = listOf(
                Config.AccountBalance(
                    accountNames = listOf("Assets:Current Assets:Checking"),
                    displayName = "Checking",
                    groupName = "Cash",
                    balanceType = Config.AccountBalance.BalanceType.CURRENT_MONTH,
                ),
                Config.AccountBalance(
                    accountNames = listOf("Liabilities:Credit Card:BOA"),
                    displayName = "BoA",
                    groupName = "Credit Cards",
                    balanceType = Config.AccountBalance.BalanceType.CURRENT_MONTH,
                ),
                Config.AccountBalance(
                    accountNames = listOf("Expenses:Groceries"),
                    displayName = "Groceries",
                    groupName = "Expenses",
                    balanceType = Config.AccountBalance.BalanceType.CURRENT_MONTH,
                ),
            ),
            leafAccountFullNameToCumulativeTotalsMap = mapOf(
                "Assets:Current Assets:Checking" to mapOf(
                    nov2026 to BigDecimal("4000.00"),
                    dec2026 to BigDecimal("5420.15"),
                    feb2027 to BigDecimal("9999.99"),
                ),
                "Liabilities:Credit Card:BOA" to mapOf(
                    nov2026 to BigDecimal("-850.00"),
                ),
            ),
            leafAccountFullNameToWithoutCumulativeTotalsMap = mapOf(
                "Expenses:Groceries" to mapOf(
                    dec2026 to BigDecimal("600.00"),
                ),
            ),
        )

        val byName = writtenBalances.associateBy { it.name }
        assertEquals(BigDecimal("5420.15"), byName.getValue("Checking").balance)
        assertEquals(BigDecimal("850.00"), byName.getValue("BoA").balance)
        assertEquals(BigDecimal.ZERO, byName.getValue("Groceries").balance)
    }
}
