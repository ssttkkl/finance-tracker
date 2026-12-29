package com.finance.tracker.data

import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

fun CashProjectionDto.toDomain(): CashProjection = CashProjection(
    projectionId = projectionId,
    occurredAt = occurredAt,
    account = account?.toDomain(),
    componentAccounts = componentAccounts.map { it.toDomain() },
    counterparty = counterparty,
    category = category?.toDomain(),
    note = note,
    amount = amount,
    currency = currency,
    economicType = economicType,
    businessLabel = businessLabel,
    composition = composition,
    memberCount = memberCount,
    acceptedRelationSummary = acceptedRelationSummary.map { it.toDomain() },
    sourceType = sourceType,
    sourceTypes = sourceTypes,
    recordId = recordId,
    visible = visible,
    hiddenReason = hiddenReason,
    transfer = transfer?.toDomain(),
    state = state, statisticsEligible = statisticsEligible, attentionCount = attentionCount,
    confirmationStatus = confirmationStatus, projectionVersion = projectionVersion, entryId = entryId, transactionId = transactionId,
    recordType = recordType, recordSubtype = recordSubtype, attentionCodes = attentionCodes,
)

fun CashProjection.toDto(): CashProjectionDto = CashProjectionDto(
    projectionId = projectionId,
    occurredAt = occurredAt,
    account = account?.toDto(),
    componentAccounts = componentAccounts.map { it.toDto() },
    counterparty = counterparty,
    category = category?.toDto(),
    note = note,
    amount = amount,
    currency = currency,
    economicType = economicType,
    businessLabel = businessLabel,
    composition = composition,
    memberCount = memberCount,
    acceptedRelationSummary = acceptedRelationSummary.map { it.toDto() },
    sourceType = sourceType,
    sourceTypes = sourceTypes,
    recordId = recordId,
    visible = visible,
    hiddenReason = hiddenReason,
    transfer = transfer?.toDto(),
    state = state, statisticsEligible = statisticsEligible, attentionCount = attentionCount,
    confirmationStatus = confirmationStatus, projectionVersion = projectionVersion, entryId = entryId, transactionId = transactionId,
    recordType = recordType, recordSubtype = recordSubtype, attentionCodes = attentionCodes,
)

fun CashEconomicTypeFilterOptionDto.toDomain(): CashEconomicTypeFilterOption = CashEconomicTypeFilterOption(
    economicType = economicType,
    businessLabels = businessLabels,
)

fun CashEconomicTypeFilterOption.toDto(): CashEconomicTypeFilterOptionDto = CashEconomicTypeFilterOptionDto(
    economicType = economicType,
    businessLabels = businessLabels,
)

fun CashFilterOptionsDto.toDomain(): CashFilterOptions = CashFilterOptions(
    categories = categories.map { it.toDomain() },
    currencies = currencies,
    economicTypes = economicTypes.map { it.toDomain() },
)

fun CashFilterOptions.toDto(): CashFilterOptionsDto = CashFilterOptionsDto(
    categories = categories.map { it.toDto() },
    currencies = currencies,
    economicTypes = economicTypes.map { it.toDto() },
)

fun CashMonthlyCurrencySummaryDto.toDomain(): CashMonthlyCurrencySummary = CashMonthlyCurrencySummary(
    currency = currency,
    income = income,
    expense = expense,
)

fun CashMonthlyCurrencySummary.toDto(): CashMonthlyCurrencySummaryDto = CashMonthlyCurrencySummaryDto(
    currency = currency,
    income = income,
    expense = expense,
)

fun CashMonthlySummaryDto.toDomain(): CashMonthlySummary = CashMonthlySummary(
    month = month,
    currencies = currencies.map { it.toDomain() },
)

fun CashMonthlySummary.toDto(): CashMonthlySummaryDto = CashMonthlySummaryDto(
    month = month,
    currencies = currencies.map { it.toDto() },
)

fun CashMonthPositionDto.toDomain(): CashMonthPosition = CashMonthPosition(
    month = month,
    startIndex = startIndex,
    endIndex = endIndex,
)

fun CashMonthPosition.toDto(): CashMonthPositionDto = CashMonthPositionDto(
    month = month,
    startIndex = startIndex,
    endIndex = endIndex,
)

fun CashPageDto.toDomain(): CashPage = CashPage(
    projectionVersion = projectionVersion,
    items = items.map { it.toDomain() },
    nextCursor = nextCursor,
    pageSize = pageSize,
    filters = filters,
    filterOptions = filterOptions.toDomain(),
    monthlySummaries = monthlySummaries.map { it.toDomain() },
    pendingItemCount = pendingItemCount,
    monthPositions = monthPositions.map { it.toDomain() },
    startIndex = startIndex,
    totalCount = totalCount,
    itemsBefore = itemsBefore,
    itemsAfter = itemsAfter,
    snapshot = snapshot,
)

fun CashPage.toDto(): CashPageDto = CashPageDto(
    projectionVersion = projectionVersion,
    items = items.map { it.toDto() },
    nextCursor = nextCursor,
    pageSize = pageSize,
    filters = filters,
    filterOptions = filterOptions.toDto(),
    monthlySummaries = monthlySummaries.map { it.toDto() },
    pendingItemCount = pendingItemCount,
    monthPositions = monthPositions.map { it.toDto() },
    startIndex = startIndex,
    totalCount = totalCount,
    itemsBefore = itemsBefore,
    itemsAfter = itemsAfter,
    snapshot = snapshot,
)

fun CashProjectionDeleteImpactDto.toDomain(): CashProjectionDeleteImpact = CashProjectionDeleteImpact(
    projectionCount = projectionCount,
    transactionCount = transactionCount,
    relationGroupCount = relationGroupCount,
)

fun CashProjectionDeleteImpact.toDto(): CashProjectionDeleteImpactDto = CashProjectionDeleteImpactDto(
    projectionCount = projectionCount,
    transactionCount = transactionCount,
    relationGroupCount = relationGroupCount,
)

fun CashProjectionDeleteResultDto.toDomain(): CashProjectionDeleteResult = CashProjectionDeleteResult(
    projectionCount = projectionCount,
    transactionCount = transactionCount,
    relationGroupCount = relationGroupCount,
    deleted = deleted,
    projectionVersion = projectionVersion,
)

fun CashProjectionDeleteResult.toDto(): CashProjectionDeleteResultDto = CashProjectionDeleteResultDto(
    projectionCount = projectionCount,
    transactionCount = transactionCount,
    relationGroupCount = relationGroupCount,
    deleted = deleted,
    projectionVersion = projectionVersion,
)
