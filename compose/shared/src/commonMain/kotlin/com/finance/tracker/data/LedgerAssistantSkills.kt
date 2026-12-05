package com.finance.tracker.data

import com.finance.tracker.business.contracts.LedgerAssistantBuiltinSkill
import com.finance.tracker.business.contracts.LEDGER_ASSISTANT_SKILLS_V3
import com.finance.tracker.business.contracts.ledgerAssistantSkillsForCapability
import com.finance.tracker.business.domain.sha256Hex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeSource

internal val ledgerAssistantSkillToolNames = setOf("read_skill", "run_script", "send_file")

internal class LedgerAssistantSkillOutcome(
    val output: JsonObject,
    val attachment: LedgerAssistantFile? = null,
    val commit: LedgerAssistantSkillCommit? = null,
    val trace: JsonObject? = null,
    val proposedDraft: JsonObject? = null,
    val ledgerResult: LedgerAssistantToolResult? = null,
)

internal class LedgerAssistantSkillCommit(
    val receipt: LedgerAssistantFileReceipt,
    val removed: Set<String> = emptySet(),
    val files: List<LedgerAssistantFileContent> = emptyList(),
    val checkBeforeCommit: suspend () -> Unit,
    val requiredSource: String? = null,
    val expectedLedgerVersion: Long? = null,
    val renewTemporaryFiles: Boolean = false,
)

internal class LedgerAssistantSkills(
    private val reader: LedgerLocalReader,
    private val store: LedgerAssistantConversations,
    private val workspaceId: String,
    private val conversationId: String,
    private val messageId: String,
    private val checkScope: suspend () -> Unit,
    private val findAttachment: (String) -> LedgerAssistantFile?,
    private val defaultTimeZoneId: String? = null,
    private val canProposeDraft: Boolean = false,
) {
    suspend fun execute(callId: String, name: String, fields: JsonObject, capability: String): LedgerAssistantSkillOutcome = try {
        checkScope()
        if (callId.isBlank() || callId.length > 512) throw LedgerAssistantScriptFailure("invalid_tool_input")
        if (name == "read_skill") {
            LedgerAssistantSkillOutcome(readLedgerAssistantSkill(fields, capability))
        } else {
            val fingerprint = sha256Hex("$messageId\u0000$name\u0000${fields.canonicalSkillArguments()}")
            val existing = store.skillReceipt(conversationId, callId)
            if (existing != null) {
                if (existing.fingerprint != fingerprint) throw LedgerAssistantScriptFailure("call_conflict")
                if (name == "send_file" && findAttachment(existing.result["attachment_id"].skillText())?.canSave(now()) != true) {
                    throw LedgerAssistantScriptFailure("file_expired")
                }
                LedgerAssistantSkillOutcome(existing.result)
            } else when (name) {
                "run_script" -> runScript(callId, fingerprint, fields, capability)
                "send_file" -> sendFile(callId, fingerprint, fields)
                else -> throw LedgerAssistantScriptFailure("invalid_tool_input")
            }
        }
    } catch (failure: LedgerAssistantScriptFailure) {
        LedgerAssistantSkillOutcome(buildJsonObject { put("error", failure.reason) })
    }

    private suspend fun runScript(
        callId: String, fingerprint: String, fields: JsonObject, capability: String,
    ): LedgerAssistantSkillOutcome {
        val script = resolveLedgerAssistantScriptResource(fields, capability)
        val input = when (val value = fields["input"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> value
            else -> throw LedgerAssistantScriptFailure("invalid_tool_input")
        }
        val usesWorkflowContract = capability == LEDGER_ASSISTANT_SKILLS_V3
        suspend fun openFiles(renewTemporaryFiles: Boolean): LedgerAssistantScriptFiles {
            val directory = store.skillFiles(conversationId, now(), renewTemporaryFiles)
            return LedgerAssistantScriptFiles(directory, messageId) { id ->
                checkScope()
                store.readSkillFile(conversationId, id, now())?.text ?: throw LedgerAssistantScriptFailure("file_expired")
            }
        }
        var files = if (usesWorkflowContract) null else openFiles(renewTemporaryFiles = true)
        var accessedFiles = false
        val ledger = LedgerAssistantScriptLedger(reader, workspaceId, defaultTimeZoneId, checkScope)
        val reads = mutableMapOf<String, Int>()
        val cardFacts = mutableMapOf<String, JsonElement>()
        var proposedDraft: JsonObject? = null
        val started = TimeSource.Monotonic.markNow()
        val value = runLedgerAssistantScript(script.text, input) { method, args ->
            checkScope()
            when (method) {
                "fs.list", "fs.readText", "fs.writeText", "fs.remove" -> {
                    val directory = files ?: openFiles(renewTemporaryFiles = false).also { files = it }
                    directory.call(method, args).also { accessedFiles = true }
                }
                "csv.stringify" -> JsonPrimitive(stringifyLedgerAssistantCsv(
                    args.singleOrNull() as? JsonArray ?: throw LedgerAssistantScriptFailure("invalid_arguments"),
                ))
                "csv.parse" -> parseLedgerAssistantCsv(args.singleOrNull().skillText())
                "ft.transactions.proposeCreate" -> {
                    if (capability != LEDGER_ASSISTANT_SKILLS_V3 || !canProposeDraft) {
                        throw LedgerAssistantScriptFailure("draft_not_allowed")
                    }
                    if (proposedDraft != null) throw LedgerAssistantScriptFailure("draft_already_proposed")
                    val proposal = args.singleOrNull() as? JsonObject ?: throw LedgerAssistantScriptFailure("invalid_arguments")
                    proposedDraft = validateLedgerScriptDraft(proposal) {
                        ledger.read("ft.accounts.list", JsonArray(emptyList())) as JsonArray
                    }
                    JsonPrimitive(true)
                }
                else -> ledger.read(method, args).also {
                    reads[method] = reads.getOrElse(method) { 0 } + 1
                    if (script.presentation?.capture(method) == true && method !in cardFacts) cardFacts[method] = it
                }
            }
        }
        ledger.checkVersion()
        val writes = files?.writes().orEmpty()
        val removed = files?.removed().orEmpty()
        val output = buildJsonObject {
            put("value", value)
            put("files", JsonArray(writes.map { it.metadata.toolMetadata() }))
        }
        val trace = buildJsonObject {
            put("elapsed_ms", started.elapsedNow().inWholeMilliseconds)
            put("reads", buildJsonObject { reads.forEach { (method, count) -> put(method, count) } })
        }
        val draft = proposedDraft
        if (draft != null) {
            if (writes.isNotEmpty() || removed.isNotEmpty()) throw LedgerAssistantScriptFailure("draft_with_file_changes")
            return LedgerAssistantSkillOutcome(output, trace = trace, proposedDraft = draft)
        }
        return LedgerAssistantSkillOutcome(
            output, trace = trace, commit = LedgerAssistantSkillCommit(
                LedgerAssistantFileReceipt(callId, fingerprint, output), removed, writes, ledger::checkVersion,
                expectedLedgerVersion = ledger.version, renewTemporaryFiles = usesWorkflowContract && accessedFiles,
            ),
            ledgerResult = script.presentation?.result(cardFacts, input, value),
        )
    }

    private suspend fun sendFile(callId: String, fingerprint: String, fields: JsonObject): LedgerAssistantSkillOutcome {
        if (fields.keys != setOf("file_ref")) throw LedgerAssistantScriptFailure("invalid_tool_input")
        val reference = fields["file_ref"].skillText()
        val attachmentId = sha256Hex("$messageId\u0000$reference")
        val previous = findAttachment(attachmentId)
        if (previous != null && !previous.canSave(now())) throw LedgerAssistantScriptFailure("file_expired")
        val created = if (previous != null) null else {
            val source = store.readSkillFile(conversationId, reference, now())
                ?.takeUnless { it.metadata.attached } ?: throw LedgerAssistantScriptFailure("file_expired")
            LedgerAssistantFileContent(source.metadata.copy(id = attachmentId, attached = true), source.text)
        }
        val metadata = created?.metadata ?: checkNotNull(previous)
        val output = metadata.toolMetadata()
        return LedgerAssistantSkillOutcome(output, created?.metadata, LedgerAssistantSkillCommit(
            LedgerAssistantFileReceipt(callId, fingerprint, output), files = listOfNotNull(created), checkBeforeCommit = checkScope,
            requiredSource = reference.takeIf { created != null },
        ))
    }

    private fun now() = Clock.System.now().toEpochMilliseconds()
}

private class LedgerAssistantScriptFiles(
    directory: List<LedgerAssistantFile>,
    private val messageId: String,
    private val read: suspend (String) -> String,
) {
    private val original = directory.filterNot { it.attached }.associateBy { it.path }
    private val attachments = directory.filter { it.attached }.associateBy { it.id }
    private val changed = linkedMapOf<String, LedgerAssistantFileContent?>()

    fun writes() = changed.values.filterNotNull()
    fun removed() = changed.keys.mapNotNull { original[it]?.id }.toSet()

    private fun files() = original.filterKeys { it !in changed }.values + writes().map { it.metadata }

    suspend fun call(method: String, args: JsonArray): JsonElement = when (method) {
        "fs.list" -> {
            if (args.isNotEmpty()) throw LedgerAssistantScriptFailure("invalid_arguments")
            val now = Clock.System.now().toEpochMilliseconds()
            JsonArray((files() + attachments.values.filter { it.canSave(now) }).map { it.toolMetadata() })
        }
        "fs.readText" -> {
            val ref = args.singleOrNull().skillText()
            val staged = writes().firstOrNull { it.metadata.id == ref || it.metadata.path == ref }
            if (staged != null) JsonPrimitive(staged.text) else {
                val file = attachments[ref] ?: files().firstOrNull { it.id == ref || it.path == ref }
                    ?: throw LedgerAssistantScriptFailure("file_not_found")
                JsonPrimitive(read(file.id))
            }
        }
        "fs.writeText" -> {
            if (args.size != 2) throw LedgerAssistantScriptFailure("invalid_arguments")
            val path = args[0].skillText()
            val candidate = newLedgerAssistantTemporaryFile(path, args[1].skillText())
            val otherBytes = files().filterNot { it.path == path }.sumOf { it.size }
            if (candidate.metadata.size + otherBytes > LEDGER_ASSISTANT_TEMP_BYTES) {
                throw LedgerAssistantScriptFailure("directory_full")
            }
            val version = sha256Hex("$messageId\u0000$path\u0000${candidate.text}")
            val stableFile = LedgerAssistantFileContent(candidate.metadata.copy(id = version), candidate.text)
            changed[path] = stableFile
            stableFile.metadata.toolMetadata()
        }
        "fs.remove" -> {
            val path = args.singleOrNull().skillText()
            ledgerAssistantFileMime(path)
            val exists = files().any { it.path == path }
            if (exists) changed[path] = null
            JsonPrimitive(exists)
        }
        else -> throw LedgerAssistantScriptFailure("unknown_method")
    }
}

private fun LedgerAssistantFile.toolMetadata() = buildJsonObject {
    put(if (attached) "attachment_id" else "file_ref", id)
    put("name", name)
    put("path", path)
    put("content_type", mimeType)
    put("bytes", size)
}

private fun JsonElement.canonicalSkillArguments(): JsonElement = when (this) {
    is JsonObject -> JsonObject(entries.sortedBy { it.key }.associate { it.key to it.value.canonicalSkillArguments() })
    is JsonArray -> JsonArray(map { it.canonicalSkillArguments() })
    else -> this
}

private fun JsonElement?.skillText(): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw LedgerAssistantScriptFailure("invalid_arguments")

internal data class BuiltinSkillResource(
    val text: String,
    val executable: Boolean = false,
    val presentation: LedgerWorkflowPresentation? = null,
)

internal fun readLedgerAssistantSkill(fields: JsonObject, capability: String = LEDGER_ASSISTANT_SKILLS_V3): JsonObject {
    if (fields.keys.any { it != "skill_id" && it != "resource" }) throw LedgerAssistantScriptFailure("skill_not_found")
    val skill = builtinSkill(fields["skill_id"].skillText(), capability)
    val path = fields["resource"]?.skillText() ?: "SKILL.md"
    val resources = builtinSkillResources.getValue(skill)
    val resource = resources[path] ?: throw LedgerAssistantScriptFailure("skill_resource_not_found")
    return buildJsonObject {
        put("skill_id", skill.id)
        put("version", "1")
        put("resource", path)
        val text = if (skill == LedgerAssistantBuiltinSkill.FT_API && capability == LEDGER_ASSISTANT_SKILLS_V3) {
            resource.text + "\n\n" + ledgerAssistantFtApiDraft
        } else resource.text
        put("text", if (path == "SKILL.md") "---\nname: ${skill.id}\ndescription: ${skill.description}\n---\n$text" else text)
        if (path == "SKILL.md") {
            put("resources", JsonArray(resources.keys.map(::JsonPrimitive)))
            put("executable_resources", JsonArray(resources.filterValues { it.executable }.keys.map(::JsonPrimitive)))
        }
    }
}

internal fun resolveLedgerAssistantScript(fields: JsonObject): String =
    resolveLedgerAssistantScriptResource(fields, LEDGER_ASSISTANT_SKILLS_V3).text

private fun resolveLedgerAssistantScriptResource(fields: JsonObject, capability: String): BuiltinSkillResource = when (fields.keys - "input") {
    setOf("code") -> BuiltinSkillResource(fields["code"].skillText(), executable = true)
    setOf("skill_id", "resource") -> {
        val skill = builtinSkill(fields["skill_id"].skillText(), capability)
        val resource = builtinSkillResources.getValue(skill)[fields["resource"].skillText()]
            ?: throw LedgerAssistantScriptFailure("skill_resource_not_found")
        if (!resource.executable) throw LedgerAssistantScriptFailure("skill_resource_not_executable")
        resource
    }
    else -> throw LedgerAssistantScriptFailure("invalid_tool_input")
}

private fun builtinSkill(id: String, capability: String): LedgerAssistantBuiltinSkill = ledgerAssistantSkillsForCapability(capability)
    .firstOrNull { it.id == id } ?: throw LedgerAssistantScriptFailure("skill_not_found")

private val builtinSkillResources = mapOf(
    LedgerAssistantBuiltinSkill.FT_API to mapOf("SKILL.md" to BuiltinSkillResource(ledgerAssistantFtApi)),
    LedgerAssistantBuiltinSkill.EXPORT to mapOf(
        "SKILL.md" to BuiltinSkillResource("""
            Use the requested date range and time zone. Ask only when a relative period cannot be resolved
            from the available context. Consult the ft-api skill when you need the ledger API contract.
            Use monthly totals or stream matching rows, keep currencies separate, and keep private rows on
            the device. After the script returns files, call send_file with the chosen files[].file_ref.

            Run a registered script by reference. The examples below are report templates; set names
            and text to match the request and the user's language.

            Monthly CSV: input.filter contains the requested monthly range; optional input.file_name
            and input.columns set the output filename and the three column headings. Returns the data row
            count and stages a CSV. For example:
            {"skill_id":"ledger-analysis-export","resource":"monthly.csv.js","input":{"filter":{"date_from":"2026-11-01","date_to":"2026-11-30","time_zone_id":"Asia/Shanghai"}}}

            CSV summary: input.file is a readable file reference or attachment ID. Optional input.file_name,
            input.title and input.row_label localize the output. Returns the data row count and stages Markdown.
            {"skill_id":"ledger-analysis-export","resource":"summary.md.js","input":{"file":"<attachment_id>"}}
        """.trimIndent()),
        "reference.md" to BuiltinSkillResource("""
            Use run_script with skill_id and resource for a registered script, or code for an original
            async function body. Both accept an optional input object. Supply no imports, wrapping function,
            or Markdown fences in code. The runtime supplies input, ft, fs and csv. For ft methods, use
            read_skill on ft-api.

            await fs.list() lists the conversation's available temporary files and attachments.
            await fs.readText(refOrPath) reads a temporary path, file_ref or attachment_id.
            await fs.writeText(path, text) stages a .csv, .md or .txt file; await fs.remove(path) removes a temporary file.
            await csv.stringify(rows) builds CSV; await csv.parse(text) returns rows as strings.
            Await every call. Files commit only when the script and ledger version check succeed.
            After success, use send_file with a file_ref returned by run_script.
        """.trimIndent()),
        "monthly.csv.js" to BuiltinSkillResource("""
            const { months } = await ft.transactions.summarize(input.filter);
            const rows = [input.columns ?? ["Month", "Currency", "Expense"]];
            for (const { month, currencies = [] } of months) {
              for (const { currency, expense } of currencies) rows.push([month, currency, expense]);
            }
            await fs.writeText(input.file_name ?? "monthly-report.csv", await csv.stringify(rows));
            return { dataRowCount: rows.length - 1 };
        """.trimIndent(), executable = true),
        "summary.md.js" to BuiltinSkillResource("""
            const rows = await csv.parse(await fs.readText(input.file));
            const count = Math.max(0, rows.length - 1);
            const heading = input.title ?? "Report summary";
            const label = input.row_label ?? "Monthly currency rows";
            await fs.writeText(input.file_name ?? "report-summary.md", "# " + heading + "\n\n" + label + ": " + count + "\n");
            return { dataRowCount: count };
        """.trimIndent(), executable = true),
    ),
) + ledgerAssistantWorkflowResources

internal suspend fun validateLedgerScriptDraft(fields: JsonObject, loadAccounts: suspend () -> JsonArray): JsonObject {
    val sanitized = ledgerAssistantTraceParameters(CREATE_ASSISTANT_TRANSACTION, fields)
    if (sanitized != fields || fields.values.any { (it as? JsonPrimitive)?.isString != true }) {
        throw LedgerAssistantScriptFailure("invalid_arguments")
    }
    val input = try {
        draftInput(fields).also {
            if (fields.getValue("amount").skillText().startsWith('-')) throw IllegalArgumentException("negative draft amount")
            Instant.parse(it.occurredAt)
        }
    } catch (_: IllegalArgumentException) {
        throw LedgerAssistantScriptFailure("invalid_arguments")
    }
    val account = loadAccounts().filterIsInstance<JsonObject>().singleOrNull {
        (it["id"] as? JsonPrimitive)?.content == input.accountId && (it["active"] as? JsonPrimitive)?.booleanOrNull != false
    } ?: throw LedgerAssistantScriptFailure("draft_account_unavailable")
    val currencies = account["currencies"] as? JsonArray
    if (JsonPrimitive(input.currency) !in currencies.orEmpty()) throw LedgerAssistantScriptFailure("draft_currency_unavailable")
    return sanitized
}
