package com.finance.tracker.business.contracts

const val LEDGER_ASSISTANT_SKILLS_V1 = "assistant-skills-v1"
const val LEDGER_ASSISTANT_SKILLS_V2 = "assistant-skills-v2"
const val LEDGER_ASSISTANT_ROUND_HEADER = "X-FT-Assistant-Round"

enum class LedgerAssistantBuiltinSkill(val id: String, val description: String) {
    EXPORT("ledger-analysis-export", "Use for ledger reports and file exports; provides workflows and reusable report examples."),
    FT_API("ft-api", "Use when writing read-only ledger scripts; documents the ft API, its data and errors."),
}

fun ledgerAssistantSkillsForCapability(capability: String?): List<LedgerAssistantBuiltinSkill> = when (capability) {
    LEDGER_ASSISTANT_SKILLS_V1 -> listOf(LedgerAssistantBuiltinSkill.EXPORT)
    LEDGER_ASSISTANT_SKILLS_V2 -> LedgerAssistantBuiltinSkill.entries
    else -> emptyList()
}
