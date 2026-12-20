package com.ramitsuri.gnucashreports.ledger

object AccountTreeBuilder {

    /**
     * Builds full colon-separated hierarchical paths (e.g. "Assets:Investments:Brokerage")
     * and sets displayName to the full account path.
     * Prevents cycles using a visited set during parent traversal.
     */
    fun resolvePaths(accounts: List<LedgerAccount>): List<LedgerAccount> {
        val accountMap = accounts.associateBy { it.guid }
        val resolvedAccounts = ArrayList<LedgerAccount>(accounts.size)

        for (account in accounts) {
            val pathComponents = ArrayList<String>()
            pathComponents.add(account.name)

            var currentParentGuid = account.parentGuid
            val visitedGuids = HashSet<String>()
            visitedGuids.add(account.guid)

            while (currentParentGuid != null) {
                val parent = accountMap[currentParentGuid] ?: break
                if (!visitedGuids.add(currentParentGuid)) {
                    // Circular reference detected; break loop
                    break
                }
                if (!parent.isRootAccount &&
                    !parent.isUuidOnlyAccount &&
                    parent.name.isNotEmpty()
                ) {
                    pathComponents.add(0, parent.name)
                }
                currentParentGuid = parent.parentGuid
            }

            val fullPath = pathComponents.joinToString(":")
            resolvedAccounts.add(
                account.copy(
                    fullPath = fullPath,
                    displayName = fullPath,
                ),
            )
        }

        return resolvedAccounts.sortedWith { a, b ->
            a.fullPath.lowercase().compareTo(b.fullPath.lowercase())
        }
    }

    /**
     * Eligible base/gains investment accounts (`ASSET` or `BANK`, excluding hidden/system accounts).
     */
    fun investmentAssetAccounts(
        accounts: List<LedgerAccount>,
        allowPlaceholder: Boolean = false,
    ): List<LedgerAccount> {
        return accounts.filter {
            val type = it.accountType.uppercase()
            val selectable = it.isSelectableAccount(allowPlaceholder = allowPlaceholder)
            selectable && (type == "ASSET" || type == "BANK")
        }
    }

    /**
     * Eligible global income transfer accounts for investment gains (`INCOME`, excluding non-selectable accounts).
     */
    fun investmentIncomeAccounts(accounts: List<LedgerAccount>): List<LedgerAccount> {
        return accounts.filter { it.isSelectable && it.accountType.uppercase() == "INCOME" }
    }

    /**
     * Orders gains candidates so direct children and descendants of `baseGuid` appear first.
     */
    fun orderedGainsAccounts(baseGuid: String, accounts: List<LedgerAccount>): List<LedgerAccount> {
        val candidates = investmentAssetAccounts(accounts)
        if (baseGuid.isEmpty()) return candidates

        val basePrefix = accounts.find { it.guid == baseGuid }?.let { "${it.fullPath}:" }
        val directChildren = ArrayList<LedgerAccount>()
        val deeperDescendants = ArrayList<LedgerAccount>()
        val others = ArrayList<LedgerAccount>()

        for (acc in candidates) {
            if (acc.parentGuid == baseGuid) {
                directChildren.add(acc)
            } else if (basePrefix != null &&
                acc.fullPath.startsWith(basePrefix) &&
                acc.guid != baseGuid
            ) {
                deeperDescendants.add(acc)
            } else {
                others.add(acc)
            }
        }
        return directChildren + deeperDescendants + others
    }

    /**
     * Suggests the best gains sub-account under `baseGuid` (preferring direct children named Gains/Change/etc.).
     */
    fun suggestedGainsAccountGuid(baseGuid: String, accounts: List<LedgerAccount>): String? {
        if (baseGuid.isEmpty()) return null
        val candidates = investmentAssetAccounts(accounts).filter { it.guid != baseGuid }
        val directChildren = candidates.filter { it.parentGuid == baseGuid }
        val gainKeywords = listOf("gain", "change", "unrealized", "market")

        val keywordMatch = directChildren.find { child ->
            val lower = child.name.lowercase()
            gainKeywords.any { lower.contains(it) }
        }
        if (keywordMatch != null) return keywordMatch.guid

        val firstChild = directChildren.firstOrNull()
        if (firstChild != null) return firstChild.guid

        val basePath = accounts.find { it.guid == baseGuid }?.fullPath
        if (basePath != null) {
            val prefix = "$basePath:"
            val descendants = candidates.filter { it.fullPath.startsWith(prefix) }
            val descendantMatch = descendants.find { desc ->
                val lower = desc.name.lowercase()
                gainKeywords.any { lower.contains(it) }
            }
            if (descendantMatch != null) return descendantMatch.guid
        }

        return null
    }
}
