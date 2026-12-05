package com.finance.tracker.data

import com.finance.tracker.business.contracts.LedgerAssistantBuiltinSkill
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

internal val ledgerAssistantWorkflowResources = mapOf(
    LedgerAssistantBuiltinSkill.RECORD to mapOf(
        "SKILL.md" to BuiltinSkillResource("""
            Use this workflow to prepare one new income or expense. The user can edit and confirm the
            resulting draft. Wait for the host's saved receipt before saying that the ledger changed.
            If an account, amount, currency or date is missing and cannot be resolved, ask for it.
            Use account and category IDs from the ledger. You can look them up through the
            ledger-transactions skill or the shared ft-api methods.

            Use draft.js with input.account_id, amount, currency, occurred_at, and record_type.
            Use exact nonnegative decimal text and an ISO-8601 timestamp with offset.
            record_type is consumption or income. Optional inputs are record_subtype, counterparty,
            note and category_id. The script stages a single draft for confirmation.

            Example run_script arguments:
            {"skill_id":"ledger-record","resource":"draft.js","input":{"account_id":"1","amount":"36.50","currency":"CNY","occurred_at":"2026-12-05T12:00:00+08:00","record_type":"consumption","counterparty":"Lunch"}}
        """.trimIndent()),
        "draft.js" to BuiltinSkillResource("""
            return await ft.transactions.proposeCreate(input);
        """.trimIndent(), executable = true),
    ),
    LedgerAssistantBuiltinSkill.TRANSACTIONS to mapOf(
        "SKILL.md" to BuiltinSkillResource("""
            Use this workflow to find transactions or inspect their source records. The shared ft-api
            skill defines filters, timestamps, account IDs, and the distinction between projection_id
            and transaction_id. Use the device zone for relative dates unless the user specifies a zone.

            search.js accepts input.filter and an optional integer input.limit from 1 to 20 (default 10).
            It returns the first matching rows in ledger order with IDs, dates, amounts and currencies.
            detail.js accepts input.projection_id from search.js and returns the displayed transaction,
            account and number of source records. Accounts and categories can be found by accounts.js
            and categories.js, each with optional input.name for matching and no other parameters.

            Example run_script arguments:
            {"skill_id":"ledger-transactions","resource":"search.js","input":{"filter":{"date_from":"2026-12-01","date_to":"2026-12-06"},"limit":5}}
        """.trimIndent()),
        "search.js" to BuiltinSkillResource("""
            const limit = input.limit ?? 10;
            if (!Number.isInteger(limit) || limit < 1 || limit > 20) throw new Error("Invalid limit");
            const rows = [];
            for await (const row of ft.transactions.list(input.filter)) {
              rows.push({
                projection_id: row.projection_id, occurred_at: row.occurred_at,
                amount: row.amount, currency: row.currency,
                counterparty: row.counterparty?.slice(0, 32) ?? null
              });
              if (rows.length >= limit) break;
            }
            return { rows };
        """.trimIndent(), executable = true, presentation = LedgerWorkflowPresentation.TRANSACTIONS),
        "detail.js" to BuiltinSkillResource("""
            const detail = await ft.transactions.get(input.projection_id);
            const row = detail.entry;
            return {
              projection_id: row.projection_id, occurred_at: row.occurred_at,
              amount: row.amount, currency: row.currency, account: row.account?.name ?? null,
              counterparty: row.counterparty?.slice(0, 64) ?? null, source_count: detail.records.length
            };
        """.trimIndent(), executable = true, presentation = LedgerWorkflowPresentation.DETAIL),
        "accounts.js" to BuiltinSkillResource("""
            if (input.name != null && typeof input.name !== "string") throw new Error("Invalid name");
            const rows = await ft.accounts.list();
            const matching = rows.filter(row => !input.name || row.name.includes(input.name));
            return { count: matching.length, accounts: matching.slice(0, 20).map(
              row => ({ id: row.id, name: row.name.slice(0, 40), currencies: row.currencies, active: row.active ?? true })
            ) };
        """.trimIndent(), executable = true, presentation = LedgerWorkflowPresentation.ACCOUNTS),
        "categories.js" to BuiltinSkillResource("""
            if (input.name != null && typeof input.name !== "string") throw new Error("Invalid name");
            const rows = await ft.categories.list();
            const matching = rows.filter(row => !input.name || row.path.some(part => part.includes(input.name)));
            return { count: matching.length, categories: matching.slice(0, 20).map(
              row => ({ id: row.id, path: row.path.join(" / ").slice(0, 64) })
            ) };
        """.trimIndent(), executable = true, presentation = LedgerWorkflowPresentation.CATEGORIES),
    ),
    LedgerAssistantBuiltinSkill.SUMMARY to mapOf(
        "SKILL.md" to BuiltinSkillResource("""
            Use this workflow for cash income and expense totals by local month and currency.
            Determine the requested period and use the effective zone. Keep currencies separate and
            use the ledger's exact totals. Consult ft-api for filters and boundary rules. Use the export
            workflow when the user requests a file instead of an answer in the conversation.

            summarize.js takes optional input.filter. It returns monthly currency totals and a pending
            count. If a broad result exceeds the script output budget, narrow the period or use a report.

            Example run_script arguments:
            {"skill_id":"ledger-summary","resource":"summarize.js","input":{"filter":{"date_from":"2026-12-01","date_to":"2026-12-31","time_zone_id":"Asia/Shanghai"}}}
        """.trimIndent()),
        "summarize.js" to BuiltinSkillResource("""
            const summary = await ft.transactions.summarize(input.filter);
            let sampleSize = 0;
            for await (const row of ft.transactions.list(input.filter)) {
              if (++sampleSize >= 20) break;
            }
            if (input.filter?.category_id) await ft.categories.list();
            return { months: summary.months, pending_item_count: summary.pending_item_count };
        """.trimIndent(), executable = true, presentation = LedgerWorkflowPresentation.SUMMARY),
    ),
)

internal enum class LedgerWorkflowPresentation(val hostMethod: String, val cardTool: String) {
    TRANSACTIONS("ft.transactions.list", "list_transactions"),
    DETAIL("ft.transactions.get", "get_transaction"),
    ACCOUNTS("ft.accounts.list", "list_accounts"),
    CATEGORIES("ft.categories.list", "list_categories"),
    SUMMARY("ft.transactions.summarize", "summarize_transactions");

    fun capture(method: String): Boolean = method == hostMethod ||
        this == SUMMARY && method in setOf(TRANSACTIONS.hostMethod, CATEGORIES.hostMethod)

    fun result(
        output: Map<String, JsonElement>,
        input: JsonObject,
        value: JsonElement,
    ): LedgerAssistantToolResult? {
        val facts = output[hostMethod] ?: return null
        val payload = when (this) {
            TRANSACTIONS -> {
                val returned = (value as? JsonObject)?.get("rows") as? JsonArray
                val count = returned?.size ?: return null
                objectWithRows(facts.objectRows("items").take(count), "items")
            }
            DETAIL -> facts as? JsonObject ?: return null
            ACCOUNTS -> objectWithRows(selectedDirectoryRows(facts, value, "accounts"), "accounts")
            CATEGORIES -> objectWithRows(selectedDirectoryRows(facts, value, "categories"), "items")
            SUMMARY -> {
                val summary = facts as? JsonObject ?: return null
                val categoryId = (input["filter"] as? JsonObject)?.workflowText("category_id")
                val category = output[CATEGORIES.hostMethod]?.workflowRows()?.firstOrNull { it.workflowText("id") == categoryId }
                buildJsonObject {
                    summary.forEach { (key, field) -> put(key, field) }
                    put("display_items", JsonArray(output[TRANSACTIONS.hostMethod]?.objectRows("items").orEmpty().take(20)))
                    category?.get("name")?.let { put("display_category", it) }
                }
            }
        }
        return LedgerAssistantToolResult(cardTool, payload)
    }
}

private fun JsonElement.workflowRows() =
    (this as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

private fun JsonElement.objectRows(name: String) =
    (this as? JsonObject)?.get(name)?.workflowRows().orEmpty()

private fun JsonObject.workflowText(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

private fun selectedDirectoryRows(facts: JsonElement, value: JsonElement, key: String): List<JsonObject> {
    val selectedIds = value.objectRows(key).mapNotNull { it.workflowText("id") }.toSet()
    return facts.workflowRows().filter { it.workflowText("id") in selectedIds }
}

private fun objectWithRows(rows: List<JsonObject>, key: String) =
    JsonObject(mapOf(key to JsonArray(rows)))
