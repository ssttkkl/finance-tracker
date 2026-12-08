package com.finance.tracker.data

import com.finance.tracker.business.contracts.LedgerAssistantBuiltinSkill
import com.finance.tracker.business.contracts.LEDGER_ASSISTANT_SKILLS_V2
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerAssistantSkillResourcesTest {
    @Test
    fun manifestEnumeratesExactlyTheReadableResourcesAndScripts() {
        for (skill in LedgerAssistantBuiltinSkill.entries) {
            val root = readLedgerAssistantSkill(arguments("""{"skill_id":"${skill.id}"}"""))
            assertEquals(root, readLedgerAssistantSkill(arguments("""{"skill_id":"${skill.id}","resource":"SKILL.md"}""")))
            val paths = (root.getValue("resources") as JsonArray).map { it.jsonPrimitive.content }
            val executable = (root.getValue("executable_resources") as JsonArray).map { it.jsonPrimitive.content }
            assertEquals(paths.distinct(), paths)
            assertEquals("SKILL.md", paths.first())
            paths.drop(1).forEach { path ->
                val file = readLedgerAssistantSkill(arguments("""{"skill_id":"${skill.id}","resource":"$path"}"""))
                assertEquals(path, file.getValue("resource").jsonPrimitive.content)
                assertTrue(file.getValue("text").jsonPrimitive.content.isNotBlank())
                assertNull(file["resources"])
                if (path in executable) {
                    assertEquals(file.getValue("text").jsonPrimitive.content,
                        resolveLedgerAssistantScript(arguments("""{"skill_id":"${skill.id}","resource":"$path"}""")))
                }
            }
            assertEquals(when (skill) {
                LedgerAssistantBuiltinSkill.FT_API -> 1
                LedgerAssistantBuiltinSkill.EXPORT -> 5
                LedgerAssistantBuiltinSkill.RECORD -> 2
                LedgerAssistantBuiltinSkill.SUMMARY -> 3
                LedgerAssistantBuiltinSkill.TRANSACTIONS -> 5
            }, paths.size)
        }
    }

    @Test
    fun legacyReadersCannotDiscoverDraftWorkflows() {
        assertEquals("skill_not_found", assertFailsWith<LedgerAssistantScriptFailure> {
            readLedgerAssistantSkill(arguments("""{"skill_id":"ledger-record"}"""), LEDGER_ASSISTANT_SKILLS_V2)
        }.reason)
        val manual = readLedgerAssistantSkill(arguments("""{"skill_id":"ft-api"}"""), LEDGER_ASSISTANT_SKILLS_V2)
        assertTrue("proposeCreate" !in manual.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun scriptDraftPreservesExactAmountAndRequiresAnEligibleAccount() = runTest {
        val draft = arguments("""{"account_id":"17","amount":"36.50","currency":"CNY","occurred_at":"2026-12-05T12:00:00+08:00","record_type":"consumption"}""")
        val accounts = JsonArray(listOf(arguments("""{"id":"17","currencies":["CNY"]}""")))
        assertEquals(draft, validateLedgerScriptDraft(draft) { accounts })
        assertEquals("draft_account_unavailable", assertFailsWith<LedgerAssistantScriptFailure> {
            validateLedgerScriptDraft(draft) { JsonArray(emptyList()) }
        }.reason)
        val badDate = JsonObject(draft + ("occurred_at" to kotlinx.serialization.json.JsonPrimitive("2026-12-05")))
        assertEquals("invalid_arguments", assertFailsWith<LedgerAssistantScriptFailure> {
            validateLedgerScriptDraft(badDate) { error("Invalid fields must fail before reading accounts") }
        }.reason)
    }

    @Test
    fun readWorkflowsAskForOrdinaryMarkdownReplies() {
        for (id in listOf("ledger-transactions", "ledger-summary", "ledger-analysis-export")) {
            val manual = readLedgerAssistantSkill(arguments("""{"skill_id":"$id"}"""))
            assertTrue("Markdown" in manual.getValue("text").jsonPrimitive.content, id)
        }
    }

    @Test
    fun ordinaryProposalCanPreFillAmountWithoutAnAccountOrTime() = runTest {
        val draft = arguments("""{"amount":"10","currency":"CNY","record_type":"consumption"}""")
        val proposed = validateLedgerScriptDraft(draft) { error("There is no selected account to resolve") }
        assertEquals("10", proposed.getValue("amount").jsonPrimitive.content)
        assertEquals("CNY", proposed.getValue("currency").jsonPrimitive.content)
        assertTrue(kotlin.time.Instant.parse(proposed.getValue("occurred_at").jsonPrimitive.content) <= kotlin.time.Clock.System.now())
        assertNull(proposed["account_id"])
    }

    @Test
    fun readsOnlyExactPathsWithinTheNamedSkill() {
        for ((skill, path) in listOf("ft-api" to "monthly.csv.js", "ledger-analysis-export" to "../reference.md",
            "ledger-analysis-export" to "unknown/file.md")) {
            val request = arguments("""{"skill_id":"$skill","resource":"$path"}""")
            assertEquals("skill_resource_not_found", assertFailsWith<LedgerAssistantScriptFailure> {
                readLedgerAssistantSkill(request)
            }.reason)
        }
        assertEquals("skill_not_found", assertFailsWith<LedgerAssistantScriptFailure> {
            readLedgerAssistantSkill(arguments("""{"skill_id":"custom-skill"}"""))
        }.reason)
    }

    @Test
    fun refusesMixedSourcesAndNonExecutablePaths() {
        assertEquals("return 1", resolveLedgerAssistantScript(arguments("""{"code":"return 1"}""")))
        checkFailure("invalid_tool_input", """{"code":"return 1","skill_id":"ledger-analysis-export","resource":"monthly.csv.js"}""")
        checkFailure("skill_resource_not_executable", """{"skill_id":"ledger-analysis-export","resource":"reference.md"}""")
        checkFailure("skill_resource_not_found", """{"skill_id":"ft-api","resource":"monthly.csv.js"}""")
        checkFailure("skill_resource_not_found", """{"skill_id":"ledger-analysis-export","resource":"../monthly.csv.js"}""")
        checkFailure("skill_not_found", """{"skill_id":"other","resource":"output.js"}""")
    }

    private fun checkFailure(reason: String, json: String) {
        assertEquals(reason, assertFailsWith<LedgerAssistantScriptFailure> {
            resolveLedgerAssistantScript(arguments(json))
        }.reason)
    }

    private fun arguments(json: String) = Json.parseToJsonElement(json) as JsonObject
}
