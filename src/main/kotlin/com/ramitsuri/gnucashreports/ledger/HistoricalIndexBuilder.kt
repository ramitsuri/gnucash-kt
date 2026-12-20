package com.ramitsuri.gnucashreports.ledger

import java.sql.Connection
import java.text.Normalizer
import kotlin.math.abs

object HistoricalIndexBuilder {

    fun normalize(text: String): String {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFD)
        val withoutDiacritics = normalized.replace(
            "\\p{InCombiningDiacriticalMarks}+".toRegex(),
            "",
        )
        return withoutDiacritics.lowercase()
            .trim()
            .replace("[^a-z0-9 ]".toRegex(), "")
            .replace("\\s+".toRegex(), " ")
    }

    private data class SplitInfo(
        val accountGuid: String,
        val valueNum: Long,
        val accountType: String,
        val accountName: String,
    )

    private data class TxInfo(
        val desc: String,
        val postDate: String,
        val splits: MutableList<SplitInfo>,
    )

    fun loadHistoryIndex(connection: Connection): HistoryIndex {
        val sql = """
            SELECT 
                t.guid AS tx_guid,
                t.description,
                t.post_date,
                s.account_guid,
                s.value_num,
                a.account_type,
                a.name AS account_name
            FROM (
                SELECT guid, description, post_date
                FROM transactions
                ORDER BY post_date DESC
                LIMIT 10000
            ) t
            JOIN splits s ON t.guid = s.tx_guid
            JOIN accounts a ON s.account_guid = a.guid
            WHERE (a.hidden IS NULL OR a.hidden = 0)
              AND (a.placeholder IS NULL OR a.placeholder = 0)
              AND a.name NOT LIKE 'Orphan%'
              AND a.name NOT LIKE 'Imbalance%'
            ORDER BY t.post_date DESC;
        """.trimIndent()

        val txOrder = ArrayList<String>()
        val txMap = LinkedHashMap<String, TxInfo>()

        connection.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val txGuid = rs.getString("tx_guid") ?: continue
                    val desc = rs.getString("description") ?: ""
                    val postDate = rs.getString("post_date") ?: ""
                    val accountGuid = rs.getString("account_guid") ?: ""
                    val valueNum = rs.getLong("value_num")
                    val accountType = rs.getString("account_type") ?: ""
                    val accountName = rs.getString("account_name") ?: ""

                    var txInfo = txMap[txGuid]
                    if (txInfo == null) {
                        txOrder.add(txGuid)
                        txInfo = TxInfo(desc = desc, postDate = postDate, splits = ArrayList())
                        txMap[txGuid] = txInfo
                    }
                    txInfo.splits.add(
                        SplitInfo(
                            accountGuid = accountGuid,
                            valueNum = valueNum,
                            accountType = accountType,
                            accountName = accountName,
                        ),
                    )
                }
            }
        }

        val tempMerchantMap = HashMap<String, HashMap<String, MerchantHistoryItem>>()
        val tempDescriptionMap = LinkedHashMap<String, HistoricalDescriptionItem>()

        for (txGuid in txOrder) {
            val tx = txMap[txGuid] ?: continue
            val fullDesc = tx.desc.trim()
            if (fullDesc.isEmpty()) continue

            val sourceSplit = tx.splits.find { it.valueNum < 0 }
            val destSplit = tx.splits.find { it.valueNum > 0 }
            val amount = destSplit?.valueNum ?: sourceSplit?.let { abs(it.valueNum) }

            val sourceGuid = sourceSplit?.accountGuid ?: ""
            val destGuid = destSplit?.accountGuid ?: ""
            val uniqueKey = "$fullDesc|$sourceGuid|$destGuid"

            val existingDesc = tempDescriptionMap[uniqueKey]
            if (existingDesc == null) {
                tempDescriptionMap[uniqueKey] = HistoricalDescriptionItem(
                    description = fullDesc,
                    sourceAccountGuid = sourceSplit?.accountGuid,
                    destinationAccountGuid = destSplit?.accountGuid,
                    lastUsedDate = tx.postDate,
                    lastAmountCents = amount,
                    count = 1,
                )
            } else {
                tempDescriptionMap[uniqueKey] = existingDesc.copy(count = existingDesc.count + 1)
            }

            val expSplit = tx.splits.find { it.accountType.equals("EXPENSE", ignoreCase = true) }
            if (expSplit != null) {
                var merchant = fullDesc
                val sepIndex = when {
                    " - " in fullDesc -> fullDesc.indexOf(" - ")
                    " – " in fullDesc -> fullDesc.indexOf(" – ")
                    else -> -1
                }
                if (sepIndex != -1) {
                    merchant = fullDesc.substring(0, sepIndex).trim()
                }

                val normKey = normalize(merchant)
                if (normKey.isNotEmpty()) {
                    val subDict = tempMerchantMap.getOrPut(normKey) { HashMap() }
                    val subKey = "$fullDesc|${expSplit.accountGuid}"
                    val existingItem = subDict[subKey]
                    if (existingItem != null) {
                        subDict[subKey] = existingItem.copy(count = existingItem.count + 1)
                    } else {
                        subDict[subKey] = MerchantHistoryItem(
                            description = fullDesc,
                            expenseAccountGuid = expSplit.accountGuid,
                            expenseAccountName = expSplit.accountName,
                            count = 1,
                            lastUsedDate = tx.postDate,
                        )
                    }
                }
            }
        }

        val finalMerchantMap = HashMap<String, List<MerchantHistoryItem>>()
        for ((normKey, subDict) in tempMerchantMap) {
            val sortedList = subDict.values.sortedWith { a, b ->
                if (a.lastUsedDate != b.lastUsedDate) {
                    b.lastUsedDate.compareTo(a.lastUsedDate)
                } else {
                    b.count.compareTo(a.count)
                }
            }
            finalMerchantMap[normKey] = sortedList
        }

        val sortedDescItems = tempDescriptionMap.values.sortedWith { a, b ->
            if (a.lastUsedDate != b.lastUsedDate) {
                b.lastUsedDate.compareTo(a.lastUsedDate)
            } else {
                b.count.compareTo(a.count)
            }
        }

        return HistoryIndex(
            merchantMap = finalMerchantMap,
            descriptionItems = sortedDescItems,
        )
    }

    fun suggestDescriptions(
        query: String,
        index: HistoryIndex,
        minCharacters: Int = 3,
        limit: Int = 6,
    ): List<HistoricalDescriptionItem> {
        val trimmed = query.trim()
        if (trimmed.length < minCharacters) return emptyList()

        val lower = trimmed.lowercase()
        val tokens = lower.split(" ").filter { it.isNotEmpty() }

        val matches = index.descriptionItems.filter { item ->
            val itemLower = item.description.lowercase()
            tokens.all { itemLower.contains(it) }
        }

        val sortedMatches = matches.sortedWith { a, b ->
            val aLower = a.description.lowercase()
            val bLower = b.description.lowercase()
            val aExact = aLower == lower
            val bExact = bLower == lower
            if (aExact != bExact) {
                return@sortedWith if (aExact) -1 else 1
            }

            val aPrefix = aLower.startsWith(lower)
            val bPrefix = bLower.startsWith(lower)
            if (aPrefix != bPrefix) {
                return@sortedWith if (aPrefix) -1 else 1
            }

            if (a.lastUsedDate != b.lastUsedDate) {
                b.lastUsedDate.compareTo(a.lastUsedDate)
            } else {
                b.count.compareTo(a.count)
            }
        }

        return sortedMatches.take(limit)
    }

    fun matchMerchant(rawMerchant: String, index: HistoryIndex): MerchantMatchResult? {
        val norm = normalize(rawMerchant)
        if (norm.isEmpty()) return null

        val items = index.merchantMap[norm]
        if (!items.isNullOrEmpty()) {
            val primary = items.first()
            val alternates = items.drop(1).map { it.description }
            return MerchantMatchResult(
                matchedMerchant = norm,
                suggestedDescription = primary.description,
                suggestedExpenseAccountGuid = primary.expenseAccountGuid,
                alternateDescriptions = alternates,
            )
        }

        var bestMatchKey: String? = null
        var bestMatchItems: List<MerchantHistoryItem>? = null

        for ((key, list) in index.merchantMap) {
            if (key.length < 3 || norm.length < 3) continue
            val isMatch = norm.startsWith(key) || key.startsWith(norm) ||
                (norm.length >= 4 && key.length >= 4 && (norm.contains(key) || key.contains(norm)))
            if (isMatch) {
                if (bestMatchKey == null || key.length > bestMatchKey.length) {
                    bestMatchKey = key
                    bestMatchItems = list
                }
            }
        }

        if (bestMatchKey != null && !bestMatchItems.isNullOrEmpty()) {
            val primary = bestMatchItems.first()
            val alternates = bestMatchItems.drop(1).map { it.description }
            return MerchantMatchResult(
                matchedMerchant = bestMatchKey,
                suggestedDescription = primary.description,
                suggestedExpenseAccountGuid = primary.expenseAccountGuid,
                alternateDescriptions = alternates,
            )
        }

        return null
    }

    fun findDuplicates(
        connection: Connection,
        cardAccountGuid: String,
        amountCents: Long,
        dateYYYYMMDD: String,
    ): Int {
        val (unhyphenatedPrefix, hyphenatedPrefix) = DateNormalization.dateToPrefixedPatterns(
            dateYYYYMMDD,
        )
        val liabilitySplitValue = -amountCents

        val sql = """
            SELECT count(*)
            FROM splits s
            JOIN transactions t ON s.tx_guid = t.guid
            WHERE s.account_guid = ?
              AND s.value_num = ?
              AND (t.post_date LIKE ? OR t.post_date LIKE ?);
        """.trimIndent()

        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, cardAccountGuid)
            stmt.setLong(2, liabilitySplitValue)
            stmt.setString(3, unhyphenatedPrefix)
            stmt.setString(4, hyphenatedPrefix)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    return rs.getInt(1)
                }
            }
        }
        return 0
    }
}
