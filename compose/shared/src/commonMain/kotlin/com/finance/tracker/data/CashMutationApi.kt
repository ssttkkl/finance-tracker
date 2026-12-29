package com.finance.tracker.data

import com.finance.tracker.business.domain.isCashOperationKey
import io.ktor.http.HttpMethod
import kotlinx.serialization.json.Json

private const val RECEIPTS = "/api/v1/cash-mutations/receipts"

internal val receiptJson = Json(apiJson) { ignoreUnknownKeys = false }

internal suspend inline fun <reified T> FinanceApiClient.requestReceipt(
    method: HttpMethod, path: String, body: Any = NoRequestBody, headers: Map<String, String> = emptyMap(),
): T = request(method, path, body, extraHeaders = headers, preserveHttpRejectionOnBodyFailure = true,
    requireResponseBody = true, decodeResponse = { receiptJson.decodeFromString<T>(it) })

suspend fun FinanceApiClient.readCashMutationReceipt(receiptId: String): CashMutationReceiptDto =
    requestReceipt(HttpMethod.Get, receiptPath(receiptId))

suspend fun FinanceApiClient.readCashMutationReceiptByKey(key: String): CashMutationReceiptDto =
    requestReceipt(HttpMethod.Get, receiptLookupPath(key))

suspend fun FinanceApiClient.readCashMutationResults(
    receiptId: String, kind: CashMutationResultKind, after: String = "0", limit: Int = 50,
): CashMutationResultPageDto {
    requireCashPageLimit(limit)
    if (!after.matches(Regex("0|[1-9][0-9]{0,18}")) || after.toLongOrNull() == null) invalidCashInput()
    return request(HttpMethod.Get, appendQuery(receiptPath(receiptId) + "/${kind.path}", listOf("after" to after, "limit" to limit.toString())))
}

suspend fun FinanceApiClient.resolveCashMutation(planId: String, idempotencyKey: String): CashMutationResolveDto =
    cashMaintenance { resolve(expectedWorkspace, planId, idempotencyKey) }

private fun receiptPath(id: String) = "$RECEIPTS/${encodePathSegment(id)}"
internal fun receiptLookupPath(key: String): String {
    if (!isCashOperationKey(key)) invalidCashInput()
    return appendQuery("$RECEIPTS/by-key", listOf("key" to key))
}
internal fun invalidCashInput(): Nothing = throw ApiFailure("import_input_invalid", 0)
internal fun requireCashRevision(revision: Long) { if (revision <= 0 || revision == Long.MAX_VALUE) invalidCashInput() }
internal fun requireCashPageLimit(limit: Int) { if (limit !in 1..200) invalidCashInput() }
internal fun cashPageQuery(cursor: String?, limit: Int): List<Pair<String, String?>> {
    requireCashPageLimit(limit)
    if ((cursor?.length ?: 0) > 4096) invalidCashInput()
    return listOf("cursor" to cursor, "limit" to limit.toString())
}
internal fun cashKeyHeaders(key: String): Map<String, String> {
    if (!isCashOperationKey(key)) invalidCashInput()
    return mapOf("Idempotency-Key" to key)
}
