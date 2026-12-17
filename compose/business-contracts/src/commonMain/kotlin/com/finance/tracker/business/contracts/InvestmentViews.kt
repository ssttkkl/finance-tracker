// 由 compose/rust/scripts/gen-identity.py 生成，请修改 ft-contracts/investment.json。
package com.finance.tracker.business.contracts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class InvestmentAssetDto(
    val ticker: String? = null,
    val amount: String? = null,
)

@Serializable
data class InvestmentCommissionDto(
    val amount: String? = null,
    val asset: String? = null,
)

@Serializable
data class InvestmentRelationDto(
    val kind: String,
    val status: String,
    val direction: String,
    @SerialName("rule_id") val ruleId: String,
    @SerialName("cash_account") val cashAccount: AccountReferenceDto,
    @SerialName("cash_amount") val cashAmount: String,
    @SerialName("cash_currency") val cashCurrency: String,
    @SerialName("cash_occurred_at") val cashOccurredAt: String,
    @SerialName("cash_counterparty") val cashCounterparty: String,
    @SerialName("cash_note") val cashNote: String,
    @SerialName("cash_source_type") val cashSourceType: String? = null,
    @SerialName("cash_record_id") val cashRecordId: String,
    val evidence: kotlinx.serialization.json.JsonObject,
)

@Serializable
data class InvestmentEventDto(
    @SerialName("event_id") val eventId: String,
    @SerialName("occurred_at") val occurredAt: String,
    val account: AccountReferenceDto,
    @SerialName("record_type") val recordType: String,
    @SerialName("record_subtype") val recordSubtype: String,
    val currency: String,
    val note: String,
    @SerialName("from_asset") val fromAsset: InvestmentAssetDto,
    @SerialName("to_asset") val toAsset: InvestmentAssetDto,
    val commission: InvestmentCommissionDto,
    @SerialName("source_type") val sourceType: String? = null,
    @SerialName("record_id") val recordId: String,
    val relations: List<InvestmentRelationDto>,
)

@Serializable
data class InvestmentEvidenceDto(
    @SerialName("data_version") val dataVersion: Long,
    val event: InvestmentEventDto,
    @SerialName("source_snapshot") val sourceSnapshot: kotlinx.serialization.json.JsonObject? = null,
    val relations: List<InvestmentRelationDto>,
)
