package com.finance.tracker.data

import com.finance.tracker.business.contracts.LedgerAssistantBuiltinSkill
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
            assertEquals(if (skill == LedgerAssistantBuiltinSkill.FT_API) 1 else 4, paths.size)
        }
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
