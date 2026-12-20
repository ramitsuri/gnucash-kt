package com.ramitsuri.gnucashreports.ledger

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountTreeBuilderTest {

    @Test
    fun testRawAccountTypePreserved() {
        val bankAcct = LedgerAccount(
            guid = "b1",
            name = "Checking",
            accountType = "BANK",
        )
        val creditAcct = LedgerAccount(
            guid = "c1",
            name = "Credit Card",
            accountType = "CREDIT",
        )

        assertEquals("BANK", bankAcct.accountType)
        assertEquals("CREDIT", creditAcct.accountType)
    }

    @Test
    fun testResolvePathsHierarchyAndSort() {
        val root =
            LedgerAccount(
                guid = "root",
                name = "Root Account",
                accountType = "ROOT",
                parentGuid = null,
            )
        val assets =
            LedgerAccount(guid = "a1", name = "Assets", accountType = "ASSET", parentGuid = "root")
        val bank =
            LedgerAccount(guid = "a2", name = "Bank", accountType = "BANK", parentGuid = "a1")
        val checking =
            LedgerAccount(guid = "a3", name = "Checking", accountType = "BANK", parentGuid = "a2")
        val expenses =
            LedgerAccount(
                guid = "e1",
                name = "Expenses",
                accountType = "EXPENSE",
                parentGuid = "root",
            )
        val food =
            LedgerAccount(guid = "e2", name = "Food", accountType = "EXPENSE", parentGuid = "e1")

        val resolved = AccountTreeBuilder.resolvePaths(
            listOf(root, checking, food, bank, expenses, assets),
        )

        val map = resolved.associateBy { it.guid }
        assertEquals("Assets", map["a1"]?.fullPath)
        assertEquals("Assets:Bank", map["a2"]?.fullPath)
        assertEquals("Assets:Bank:Checking", map["a3"]?.fullPath)
        assertEquals("Expenses", map["e1"]?.fullPath)
        assertEquals("Expenses:Food", map["e2"]?.fullPath)

        // Verify sorted case-insensitively by fullPath
        val paths = resolved.map { it.fullPath }
        assertEquals(
            listOf(
                "Assets",
                "Assets:Bank",
                "Assets:Bank:Checking",
                "Expenses",
                "Expenses:Food",
                "Root Account",
            ),
            paths,
        )
    }

    @Test
    fun testCycleBreakingInParentHierarchy() {
        // Create cyclic accounts: c1 -> c2 -> c1
        val c1 =
            LedgerAccount(guid = "c1", name = "Cycle 1", accountType = "ASSET", parentGuid = "c2")
        val c2 =
            LedgerAccount(guid = "c2", name = "Cycle 2", accountType = "ASSET", parentGuid = "c1")

        val resolved = AccountTreeBuilder.resolvePaths(listOf(c1, c2))

        val map = resolved.associateBy { it.guid }
        // Should break cycle without throwing StackOverflowError
        assertTrue(map["c1"]?.fullPath?.isNotEmpty() == true)
        assertTrue(map["c2"]?.fullPath?.isNotEmpty() == true)
    }

    @Test
    fun testAccountExclusionsAndSelectability() {
        val root = LedgerAccount(guid = "r", name = "Root Account", accountType = "ROOT")
        val uuidAcct =
            LedgerAccount(
                guid = "u",
                name = "1234567890abcdef1234567890abcdef",
                accountType = "ASSET",
            )
        val orphan = LedgerAccount(guid = "o", name = "Orphan-USD", accountType = "ASSET")
        val imbalance = LedgerAccount(guid = "i", name = "Imbalance-USD", accountType = "ASSET")
        val placeholder =
            LedgerAccount(
                guid = "p",
                name = "Parent Category",
                accountType = "ASSET",
                placeholder = true,
            )
        val hidden =
            LedgerAccount(guid = "h", name = "Old Account", accountType = "ASSET", hidden = true)
        val valid =
            LedgerAccount(
                guid = "v",
                name = "Checking",
                accountType = "BANK",
                fullPath = "Assets:Checking",
            )

        assertTrue(root.isRootAccount)
        assertFalse(root.isSelectable)

        assertTrue(uuidAcct.isUuidOnlyAccount)
        assertFalse(uuidAcct.isSelectable)

        assertTrue(orphan.isOrphanOrImbalance)
        assertFalse(orphan.isSelectable)

        assertTrue(imbalance.isOrphanOrImbalance)
        assertFalse(imbalance.isSelectable)

        assertFalse(placeholder.isSelectable)
        assertTrue(placeholder.isSelectableAccount(allowPlaceholder = true))

        assertFalse(hidden.isSelectable)
        assertFalse(hidden.isSelectableAccount(allowPlaceholder = true))

        assertTrue(valid.isSelectable)
    }
}
