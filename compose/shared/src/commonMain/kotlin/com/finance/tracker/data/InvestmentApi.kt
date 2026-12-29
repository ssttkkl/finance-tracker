package com.finance.tracker.data

import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString

suspend fun FinanceApiClient.fetchInvestmentPage(filters: InvestmentFiltersDto, cursor: String? = null): InvestmentPageDto =
    withOnlineCredentials { credentials, _, _ ->
        val path = appendQuery("/api/v1/investment-events", listOf(
            "date_from" to filters.dateFrom,
            "date_to" to filters.dateTo,
            "account_id" to filters.accountId,
            "record_type" to filters.recordType,
            "ticker" to filters.ticker,
            "timezone" to getLocalTimeZoneId(),
            "cursor" to cursor,
        ))
        request(HttpMethod.Get, path, credentials = credentials, clearUnauthorizedToken = false)
    }

suspend fun FinanceApiClient.fetchInvestmentEvidence(eventId: String): InvestmentEvidenceDto =
    withOnlineCredentials { credentials, token, workspace ->
        val calls = com.finance.tracker.client.InvestmentCalls(clientHttp(credentials, clearUnauthorizedToken = false))
        val result = calls.investmentEvidence(token, workspace, encodePathSegment(eventId))
        val event = result.event
        val source = event.sourceType
        val matches = if (source.isNullOrEmpty()) {
            val id = eventId.removePrefix("ledger:").toLongOrNull()
            id != null && id > 0 && eventId == "ledger:$id"
        } else {
            source != "ledger" && ':' !in source && event.recordId.isNotEmpty() && eventId == "$source:${event.recordId}"
        }
        if (!matches || result.dataVersion < 0 || event.eventId != eventId || event.relations != result.relations) {
            throw ApiFailure("protocol_error", 200)
        }
        result
    }

suspend fun FinanceApiClient.fetchInvestmentPortfolio(
    displayCurrency: String? = null,
    period: String = "24h",
    phase: String = "valuation",
): PortfolioDto = request(
    HttpMethod.Get,
    appendQuery("/api/v1/investment-portfolio", listOf(
        "timezone" to getLocalTimeZoneId(),
        "display_currency" to displayCurrency,
        "period" to period,
        "phase" to phase,
    )),
)

suspend fun FinanceApiClient.refreshInvestmentPortfolio(displayCurrency: String? = null, period: String = "24h"): PortfolioRefreshAcceptedDto = request(
    HttpMethod.Post,
    appendQuery("/api/v1/investment-portfolio/refresh", listOf(
        "timezone" to getLocalTimeZoneId(),
        "display_currency" to displayCurrency,
        "period" to period,
    )),
)

suspend fun FinanceApiClient.streamInvestmentPortfolio(
    displayCurrency: String? = null,
    period: String = "24h",
    onPortfolio: (PortfolioDto) -> Unit,
    onRefreshError: () -> Unit,
) {
    try {
        val origin = normalizeApiOrigin(baseUrl(), allowInsecureHttp)
        val token = readToken()
        val path = appendQuery("/api/v1/investment-portfolio/stream", listOf(
            "timezone" to getLocalTimeZoneId(),
            "display_currency" to displayCurrency,
            "period" to period,
        ))
        httpClient.sse(urlString = origin + path, request = {
            header(HttpHeaders.Accept, "text/event-stream")
            if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
        }) {
            if (call.response.status.value !in 200..299) {
                onRefreshError()
                return@sse
            }
            incoming.collect { event ->
                when (event.event) {
                    "portfolio" -> {
                        val portfolio = decodeInvestmentPortfolioEvent(event.event, event.data)
                        if (portfolio == null) onRefreshError() else onPortfolio(portfolio)
                    }
                    "refresh_error" -> onRefreshError()
                }
            }
        }
    } catch (cause: CancellationException) {
        throw cause
    } catch (_: Throwable) {
        onRefreshError()
    }
}

suspend fun FinanceApiClient.fetchInvestmentAccounts(): List<AccountDto> =
    withOnlineCredentials { credentials, _, _ ->
        request<AccountListDto>(
            HttpMethod.Get, "/api/v1/accounts?view=investment",
            credentials = credentials, clearUnauthorizedToken = false,
        ).items
    }


@Serializable
data class PortfolioRefreshAcceptedDto(val accepted: Boolean)

@Serializable
private data class InvestmentPortfolioStreamDto(val version: Long? = null, val portfolio: PortfolioDto? = null)

internal fun decodeInvestmentPortfolioEvent(event: String?, data: String?): PortfolioDto? {
    if (event != "portfolio" || data.isNullOrBlank()) return null
    return runCatching { apiJson.decodeFromString<InvestmentPortfolioStreamDto>(data).portfolio }.getOrNull()
}
