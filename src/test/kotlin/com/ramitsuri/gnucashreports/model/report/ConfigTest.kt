package com.ramitsuri.gnucashreports.model.report

import com.ramitsuri.gnucashreports.model.ClientConfig
import com.ramitsuri.gnucashreports.model.report.Config.Report.Filter
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ConfigTest {

    @Test
    fun includeConfigReportFilterTest() {
        Filter.Include(
            listOf(
                "Assets:Investments:Retirement",
                "Assets:Current Assets:HSA",
            ),
        ).apply {
            assertCanInclude("Assets:Investments:Retirement")
            assertCanInclude("Assets:Investments:Retirement:Contribution")
            assertCanInclude("Assets:Investments:Retirement:Gains")

            assertCanInclude("Assets:Current Assets:HSA")
            assertCanInclude("Assets:Current Assets:HSA:Contribution")
            assertCanInclude("Assets:Current Assets:HSA:Gains")

            assertCanNotInclude("Assets:Investments:Spouse Retirement")
            assertCanNotInclude("Expenses:Taxes")
            assertCanNotInclude("Expenses")
            assertCanNotInclude("Assets:Investments")
            assertCanNotInclude("Assets")
            assertCanNotInclude("Assets:Current Assets")
            assertCanNotInclude("Assets")
        }
    }

    @Test
    fun excludeConfigReportFilterTest() {
        Filter.Exclude(
            listOf(
                "Expenses:Taxes",
            ),
        ).apply {
            assertCanInclude("Expenses:Medical")
            assertCanInclude("Expenses:Food")
            assertCanInclude("Expenses")

            assertCanInclude("Assets:Current Assets")
            assertCanInclude("Assets")

            assertCanNotInclude("Expenses:Taxes:State")
            assertCanNotInclude("Expenses:Taxes:City")
            assertCanNotInclude("Expenses:Taxes")
        }
    }

    @Test
    fun decodesLegacyConfigWithoutClientConfigOrAnnualTarget() {
        val legacyJson = """
            {
              "file": "input/v1.0.gnucash",
              "assets_root_account": "Assets",
              "expense_root_account": "Expenses",
              "income_root_account": "Income",
              "liabilities_root_account": "Liabilities",
              "reports": [],
              "recent_transactions_only": false,
              "tx_group_config": {
                "days_in_past_to_include": 30,
                "tx_groups": []
              },
              "account_balances": [
                {
                  "account_names": ["Assets:Current Assets:Checking"],
                  "display_name": "Checking",
                  "group_name": "Cash",
                  "balance": "CURRENT_MONTH"
                }
              ]
            }
        """.trimIndent()

        val config = Json.decodeFromString<Config>(legacyJson)

        assertEquals(
            ClientConfig(
                excludedTopExpenseAccounts = listOf("Expenses:Apartment Rent"),
                cashGroupName = "Cash",
                creditCardsGroupName = "Credit Cards",
                retirementGroupName = "Retirement",
                travelGroupName = "Travel",
                topExpensesLimit = 5,
                recentTransactionsLimit = 3,
            ),
            config.clientConfig,
        )
        assertNull(config.accountBalances.single().annualTarget)
    }

    @Test
    fun decodesPartialClientConfigWithFieldDefaults() {
        val partialJson = """
            {
              "top_expenses_limit": 8
            }
        """.trimIndent()

        val clientConfig = Json.decodeFromString<ClientConfig>(partialJson)

        assertEquals(listOf("Expenses:Apartment Rent"), clientConfig.excludedTopExpenseAccounts)
        assertEquals("Cash", clientConfig.cashGroupName)
        assertEquals("Credit Cards", clientConfig.creditCardsGroupName)
        assertEquals("Retirement", clientConfig.retirementGroupName)
        assertEquals("Travel", clientConfig.travelGroupName)
        assertEquals(8, clientConfig.topExpensesLimit)
        assertEquals(3, clientConfig.recentTransactionsLimit)
    }

    @Test
    fun decodesAccountBalanceAnnualTargetAsDecimalString() {
        val json = """
            {
              "account_names": ["Assets:Investments:Spouse Retirement:401K:Contribution"],
              "display_name": "401K Jess",
              "group_name": "Retirement",
              "balance": "CURRENT_YEAR",
              "annual_target": "23500"
            }
        """.trimIndent()

        val accountBalance = Json.decodeFromString<Config.AccountBalance>(json)

        assertEquals(BigDecimal("23500"), accountBalance.annualTarget)
    }

    @Test
    fun decodesExplicitNullAnnualTargetAsNull() {
        val json = """
            {
              "account_names": ["Assets:Current Assets:Checking"],
              "display_name": "Checking",
              "group_name": "Cash",
              "balance": "CURRENT_MONTH",
              "annual_target": null
            }
        """.trimIndent()

        val accountBalance = Json.decodeFromString<Config.AccountBalance>(json)

        assertNull(accountBalance.annualTarget)
    }

    @Test
    fun decodesFullConfigWithClientConfigAndRetirementTargets() {
        val fullJson = """
            {
              "file": "input/v1.0.gnucash",
              "assets_root_account": "Assets",
              "expense_root_account": "Expenses",
              "income_root_account": "Income",
              "liabilities_root_account": "Liabilities",
              "reports": [],
              "recent_transactions_only": false,
              "tx_group_config": {
                "days_in_past_to_include": 90,
                "tx_groups": []
              },
              "account_balances": [
                {
                  "account_names": ["Assets:Current Assets:Checking"],
                  "display_name": "Checking",
                  "group_name": "Cash",
                  "balance": "CURRENT_MONTH"
                },
                {
                  "account_names": ["Assets:Investments:Spouse Retirement:401K:Contribution"],
                  "display_name": "401K Jess",
                  "group_name": "Retirement",
                  "balance": "CURRENT_YEAR",
                  "annual_target": "23500"
                },
                {
                  "account_names": ["Assets:Investments:Retirement:401K (3):Contribution"],
                  "display_name": "401K Ramit",
                  "group_name": "Retirement",
                  "balance": "CURRENT_YEAR",
                  "annual_target": "23500"
                },
                {
                  "account_names": [
                    "Assets:Current Assets:HSA (Spouse):Contribution",
                    "Assets:Current Assets:HSA (Spouse):Employer"
                  ],
                  "display_name": "HSA Jess",
                  "group_name": "Retirement",
                  "balance": "CURRENT_YEAR",
                  "annual_target": "8550"
                },
                {
                  "account_names": ["Liabilities:Credit Card:BOA"],
                  "display_name": "BoA",
                  "group_name": "Credit Cards",
                  "balance": "CURRENT_MONTH"
                }
              ],
              "client_config": {
                "excluded_top_expense_accounts": ["Expenses:Apartment Rent"],
                "cash_group_name": "Cash",
                "credit_cards_group_name": "Credit Cards",
                "retirement_group_name": "Retirement",
                "travel_group_name": "Travel",
                "top_expenses_limit": 5,
                "recent_transactions_limit": 3
              }
            }
        """.trimIndent()

        val config = Json.decodeFromString<Config>(fullJson)

        assertEquals(
            ClientConfig(
                excludedTopExpenseAccounts = listOf("Expenses:Apartment Rent"),
                cashGroupName = "Cash",
                creditCardsGroupName = "Credit Cards",
                retirementGroupName = "Retirement",
                travelGroupName = "Travel",
                topExpensesLimit = 5,
                recentTransactionsLimit = 3,
            ),
            config.clientConfig,
        )

        val targetsByName = config.accountBalances.associate { it.displayName to it.annualTarget }
        assertEquals(BigDecimal("23500"), targetsByName["401K Jess"])
        assertEquals(BigDecimal("23500"), targetsByName["401K Ramit"])
        assertEquals(BigDecimal("8550"), targetsByName["HSA Jess"])
        config.accountBalances
            .filter { it.groupName != "Retirement" }
            .forEach {
                assertNull(it.annualTarget, "Expected null annualTarget for ${it.displayName}")
            }
    }

    private fun Filter.assertCanInclude(account: String) {
        assertTrue(canInclude(account))
    }

    private fun Filter.assertCanNotInclude(account: String) {
        assertFalse(canInclude(account))
    }
}
