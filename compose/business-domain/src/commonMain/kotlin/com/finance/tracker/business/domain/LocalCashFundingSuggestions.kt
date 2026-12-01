package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.*

@kotlinx.serialization.Serializable
class CashImportPreparationAccount(val id: String, val revision: String, val active: Boolean, val type: String)

/** Account preselection only: publishing a mapping still requires the actual used choices. */
@kotlinx.serialization.Serializable
class CashImportPreparationFacts(
    val accounts: List<CashImportPreparationAccount>,
    val accountAliases: List<LedgerAccountAliasFactDto>,
    val statementAccountMappings: List<LedgerStatementMappingFactDto>,
) {
    constructor(facts: LedgerFactsDto) : this(
        facts.accounts.map { CashImportPreparationAccount(it.id, it.revision, it.active, it.type) },
        facts.accountAliases,
        facts.statementAccountMappings,
    )
}

fun suggestLocalCashFundingAccounts(groups: List<CashFundingGroup>, source: LedgerSnapshotDto): Map<String, CashFundingSuggestion> =
    suggestLocalCashFundingAccounts(groups, CashImportPreparationFacts(source.facts))

internal fun suggestLocalCashFundingAccounts(groups: List<CashFundingGroup>, source: CashImportPreparationFacts): Map<String, CashFundingSuggestion> =
    CashFundingSuggestionRules(
        { keys ->
            val requested = keys.toSet()
            source.statementAccountMappings.mapNotNull { mapping ->
                val key = CashFundingMappingKey(mapping.sourceType, mapping.identityKind, mapping.sourceAccountKey)
                if (key in requested) key to mapping.accountId else null
            }.toMap()
        },
        { keys ->
            val requested = keys.toSet()
            source.accountAliases.filter { (it.aliasType to it.aliasValue) in requested }
                .groupBy { it.aliasType to it.aliasValue }.mapValues { (_, aliases) -> aliases.map { it.accountId }.toSet() }
        },
        { ids ->
            val requested = ids.toSet()
            source.accounts.filter { it.id in requested }.associate {
                it.id to CashFundingSuggestionAccount(it.id, it.revision.toLong(), it.active, it.type)
            }
        },
    ).suggest(groups)
