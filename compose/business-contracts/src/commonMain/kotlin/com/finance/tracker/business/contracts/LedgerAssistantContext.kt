package com.finance.tracker.business.contracts

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

const val LEDGER_ASSISTANT_CONTEXT_VERSION = 1
const val LEDGER_ASSISTANT_PROVIDER_OVERFLOW = "assistant_provider_context_overflow"
const val LEDGER_ASSISTANT_HISTORY_BYTES = 480 * 1024

@Serializable
data class LedgerAssistantContextPolicy(
    @Required val maxHistoryBytes: Int = LEDGER_ASSISTANT_HISTORY_BYTES,
    val triggerTokens: Int? = null,
    val retainTokens: Int? = null,
    @Required val version: Int = LEDGER_ASSISTANT_CONTEXT_VERSION,
    val skillCapability: String? = null,
)
