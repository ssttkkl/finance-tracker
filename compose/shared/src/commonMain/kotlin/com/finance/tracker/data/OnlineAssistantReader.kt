package com.finance.tracker.data

import com.finance.tracker.business.contracts.CashFiltersDto
import com.finance.tracker.business.contracts.CashPageRequestDto
import com.finance.tracker.business.contracts.CashSourceComponentDto
import com.finance.tracker.business.contracts.CashSourceEvidenceDto
import com.finance.tracker.business.contracts.CashSourceMemberDto
import com.finance.tracker.business.contracts.CategoryDirectoryDto
import com.finance.tracker.business.contracts.CategoryDirectoryItemDto
import com.finance.tracker.core.LocalCashSourceRecords
import com.finance.tracker.core.getLocalTimeZoneId
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 工具和记账确认卡共用当前会话的在线读接口。 */
internal class OnlineAssistantReader(private val operations: CashBusinessOperations) : LedgerLocalReader {
    private suspend fun <T> read(block: suspend FinanceApiClient.() -> T): T =
        operations.run { api, _ -> api.block() }

    override suspend fun ledgerVersion() = read { onlineLedgerVersion() }

    override suspend fun page(
        filters: CashFiltersDto, timeZoneId: String?, cursor: String?, startIndex: Int?,
        expectedLedgerSeq: Long?, limit: Int,
    ) = read {
        onlineCashPage(CashPageRequestDto(filters, timeZoneId ?: getLocalTimeZoneId(), limit,
            cursor = cursor, startIndex = startIndex, expectedLedgerSeq = expectedLedgerSeq))
    }

    private suspend fun catalog() = read { onlineCashCatalog() }
    override suspend fun accounts() = catalog().accounts
    override suspend fun options() = catalog().options
    override suspend fun categories() = catalog().categories.toAssistantDirectory()

    private fun com.finance.tracker.business.contracts.CatalogCategoriesDto.toAssistantDirectory() =
        CategoryDirectoryDto(revision, items.map { item ->
            CategoryDirectoryItemDto(item.id, item.parentId, item.name, item.description,
                item.ancestors.map { it.name } + item.name, item.depth, item.sortOrder, item.revision)
        })

    suspend fun draftCatalog() = catalog().let {
        AssistantDraftCatalog(it.accounts.filter { account -> account.active }, it.categories.toAssistantDirectory(), it.options)
    }

    override suspend fun currentGroup(projectionId: String) = read { onlineCashMembers(projectionId) }
    override suspend fun record(transactionId: String) = read { onlineCashRecord(transactionId) }
    override suspend fun sourceRecords(projectionId: String) = read {
        val source = onlineCashSources(projectionId)
        val members = source.members.map { member ->
            fun text(key: String) = (member.fields[key] as? JsonPrimitive)?.contentOrNull
            CashSourceMemberDto(
                member.id, member.rowRevision, text("occurred_at"), text("amount"), text("currency"),
                text("counterparty") ?: throw ApiFailure("protocol_error", 200),
                text("note") ?: throw ApiFailure("protocol_error", 200),
                accountName = member.accountName,
                components = member.components.map {
                    CashSourceComponentDto(it.id, it.amount, it.currency, accountName = it.accountName, label = it.label)
                },
            )
        }
        LocalCashSourceRecords(CashSourceEvidenceDto(source.projectionVersion, source.projection, members), emptyMap())
    }
}

internal data class AssistantDraftCatalog(
    val accounts: List<com.finance.tracker.business.contracts.AccountReferenceDto>,
    val categories: CategoryDirectoryDto,
    val options: com.finance.tracker.business.contracts.LedgerOptionsDto,
)
