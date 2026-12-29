package com.finance.tracker.data

import com.finance.tracker.business.contracts.ClosedImportDto
import com.finance.tracker.business.contracts.ImportContextRequestDto
import com.finance.tracker.business.contracts.OnlineImportReceiptDto
import com.finance.tracker.business.contracts.OnlineReceiptRequestDto
import com.finance.tracker.domain.ImportFrozenCommand

internal suspend fun FinanceApiClient.onlineImportReceipt(receiptId: String): OnlineImportReceiptDto =
    planRequest { token, workspace -> onlineImportReceipt(token, workspace, OnlineReceiptRequestDto(receiptId, null)) }

internal suspend fun FinanceApiClient.onlineImportReceiptByKey(key: String): OnlineImportReceiptDto =
    planRequest { token, workspace -> onlineImportReceipt(token, workspace, OnlineReceiptRequestDto(null, key)) }

internal sealed interface OnlineImportExit {
    data class Closed(val session: ClosedImportDto) : OnlineImportExit
    data class Committed(val receipt: OnlineImportReceiptDto) : OnlineImportExit
}

internal suspend fun FinanceApiClient.finishOnlineImport(
    sessionId: String, frozen: ImportFrozenCommand?,
): OnlineImportExit {
    if (frozen != null) {
        resolveOnlineImport(sessionId, frozen).receipt?.let { return OnlineImportExit.Committed(it) }
    }
    val closed = try {
        planRequest { token, workspace -> cancelImport(token, workspace, ImportContextRequestDto(sessionId)) }
    } catch (failure: ApiFailure) {
        if (frozen == null || failure.status != 409 || failure.code != "import_batch_already_committed") throw failure
        // 查询和关闭之间，另一份预览可能已完成提交。
        val receipt = resolveOnlineImport(sessionId, frozen).receipt ?: throw failure
        return OnlineImportExit.Committed(receipt)
    }
    if (frozen != null && closed.sessionRevision <= frozen.revision) throw ApiFailure("protocol_error", 200)
    return OnlineImportExit.Closed(closed)
}
