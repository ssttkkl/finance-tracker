package com.finance.tracker.domain

data class LedgerCacheScope(val apiOrigin: String, val principal: String, val workspaceId: String) {
    init { require(apiOrigin.isNotBlank() && principal.isNotBlank() && workspaceId.isNotBlank()) }
}
