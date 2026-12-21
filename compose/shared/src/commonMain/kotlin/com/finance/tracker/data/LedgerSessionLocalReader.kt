package com.finance.tracker.data

import com.finance.tracker.business.contracts.AccountReferenceDto
import com.finance.tracker.business.contracts.CashCurrentMembersDto
import com.finance.tracker.business.contracts.CashCurrentRecordDto
import com.finance.tracker.business.contracts.CashSourceEvidenceDto
import com.finance.tracker.business.contracts.CashFiltersDto
import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.business.contracts.CategoryDirectoryDto
import com.finance.tracker.business.contracts.LedgerOptionsDto
import com.finance.tracker.business.contracts.SessionDto

/** 助手按需读取当前工作区的在线数据。 */
internal interface AssistantLedgerReader {
    suspend fun page(filters: CashFiltersDto = CashFiltersDto(), timeZoneId: String? = null,
        cursor: String? = null, startIndex: Int? = null, expectedLedgerSeq: Long? = null, limit: Int = 20): CashPageDto?
    suspend fun ledgerVersion(): Long? = page(limit = 1)?.projectionVersion

    suspend fun currentGroup(projectionId: String): CashCurrentMembersDto?
    suspend fun record(transactionId: String): CashCurrentRecordDto?
    suspend fun sourceRecords(projectionId: String): CashSourceEvidenceDto?

    suspend fun categories(): CategoryDirectoryDto?
    suspend fun options(): LedgerOptionsDto?
    suspend fun accounts(): List<AccountReferenceDto>?
}

/** 已验证的会话只管理本机未决操作与助手对话。 */
internal interface LedgerSessionLocal : LedgerSessionResource {
    /** The exact bearer token this operation was created for; used to scope rejection cleanup. */
    val token: String?
    suspend fun restore(): SessionDto
    suspend fun cashCreationJournal(): CashCreationJournal? = null
    suspend fun assistantConversations(): LedgerAssistantConversations? = null
}
