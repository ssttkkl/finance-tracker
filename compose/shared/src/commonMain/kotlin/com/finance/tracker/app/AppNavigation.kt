package com.finance.tracker.app

import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*

data class AppDestination(
    val page: AppPage,
    val titleKey: String,
    val semanticId: String,
)

val appDestinations = listOf(
    AppDestination(AppPage.CASH_LEDGER, "navigation_cash_ledger", "navigation-item-cash-ledger"),
    AppDestination(AppPage.INVESTMENT_HOLDINGS, "navigation_investment_holdings", "navigation-item-investment-holdings"),
    AppDestination(AppPage.INVESTMENT_EVENTS, "navigation_investment_events", "navigation-item-investment-events"),
    AppDestination(AppPage.WORKSPACE_MANAGEMENT, "navigation_workspace_management", "navigation-item-workspace-management"),
)

private val systemAdminDestination =
    AppDestination(AppPage.SYSTEM_ADMIN, "navigation_system_admin", "navigation-item-system-admin")

/** 运维面板只对系统管理员可见，并且只出现在提供浏览器地址的端。 */
internal fun navigationDestinations(systemAdmin: Boolean, hasBrowserLocation: Boolean): List<AppDestination> =
    if (systemAdmin && hasBrowserLocation) appDestinations + systemAdminDestination else appDestinations

internal fun primaryPageFor(page: AppPage): AppPage = when (page) {
    AppPage.CASH_IMPORT -> AppPage.CASH_LEDGER
    AppPage.CASH_CATEGORIES -> AppPage.WORKSPACE_MANAGEMENT
    else -> page
}

fun titleKeyFor(page: AppPage): String = when (page) {
    AppPage.LEDGER_ASSISTANT -> "assistant_title"
    AppPage.INVITATION -> "navigation_invitation"
    AppPage.NOT_FOUND -> "navigation_not_found"
    AppPage.CASH_IMPORT -> "cash_import_title"
    AppPage.CASH_CATEGORIES -> "navigation_workspace_management"
    AppPage.SYSTEM_ADMIN -> "navigation_system_admin"
    else -> appDestinations.first { it.page == page }.titleKey
}
