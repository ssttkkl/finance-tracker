"""从 ft-contracts 生成 Compose 身份、收支和投资请求、响应及调用。"""
import argparse
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
CONTRACTS = ROOT.parent / "business-contracts/src/commonMain/kotlin/com/finance/tracker/business/contracts"
DOMAIN = ROOT.parent / "business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain"
CLIENT = ROOT.parent / "client-operations/src/commonMain/kotlin/com/finance/tracker/client"
SCHEMA = json.loads((ROOT / "crates/ft-contracts/identity.json").read_text())
INVESTMENT = json.loads((ROOT / "crates/ft-contracts/investment.json").read_text())
CASH = json.loads((ROOT / "crates/ft-contracts/cash-ledger.json").read_text())
HEADER = "// 由 compose/rust/scripts/gen-identity.py 生成，请修改 ft-contracts/identity.json。"
TYPES = {
    "String": "String", "bool": "Boolean", "Role": "Role", "UserSummary": "UserDto",
    "WorkspaceSummary": "WorkspaceDto", "SessionState": "SessionDto",
    "SessionResponse": "AuthResponseDto", "Credentials": "CredentialsDto",
    "WorkspaceName": "WorkspaceNameDto", "RenamedWorkspace": "RenamedWorkspaceDto",
    "DeletedWorkspace": "DeletedWorkspaceDto",
    "i64": "Long", "i32": "Int",
    "CreateInvitationRequest": "CreateInvitationRequestDto", "CreatedInvitation": "CreatedInvitationDto",
    "WorkspaceDetails": "WorkspaceDetailsDto", "Member": "MemberDto", "WorkspaceMembers": "WorkspaceMembersDto",
    "SetMemberRole": "SetMemberRoleDto", "UpdatedMember": "UpdatedMemberDto", "RemovedMember": "RemovedMemberDto",
    "InvitationWorkspace": "InvitationWorkspaceDto", "InvitationPreview": "InvitationPreviewDto",
    "Acknowledgement": "AcknowledgementDto",
    "CreateWorkspaceRequest": "CreateWorkspaceRequestDto", "CreatedWorkspace": "CreatedWorkspaceDto",
}


def fields(model):
    for key, kind in SCHEMA["models"][model].items():
        if key == "extends":
            yield from fields(kind)
        else:
            yield key, kind


def field(model, key, kind):
    parts = key.split("_")
    name = parts[0] + "".join(p.title() for p in parts[1:])
    if (model, key) == ("SessionResponse", "token"):
        name = "accessToken"
    annotation = f'@SerialName("{key}") ' if key != name else ""
    if kind.endswith("[]"):
        kotlin = f"List<{TYPES[kind[:-2]]}> = emptyList()"
    elif kind.endswith("?"):
        kotlin = TYPES[kind[:-1]] + "? = null"
    else:
        kotlin = TYPES[kind]
    if (model, key) == ("UserSummary", "id"):
        kotlin += ' = ""'
    default = SCHEMA.get("defaults", {}).get(model, {}).get(key)
    if type(default) is int:
        annotation += "@kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) "
        kotlin += f" = {default}"
    elif " = " in kotlin and not kind.endswith("?"):
        annotation += "@Required "
    return f"    {annotation}val {name}: {kotlin},"


def models():
    lines = [HEADER, "package com.finance.tracker.business.contracts", "",
             "import kotlinx.serialization.Required", "import kotlinx.serialization.SerialName", "import kotlinx.serialization.Serializable", "",
             "@Serializable", "enum class Role(val canWrite: Boolean) {"]
    for name, writable in SCHEMA["roles"].items():
        lines.append(f'    @SerialName("{name}") {name.upper()}({json.dumps(writable)}),')
    lines.append("}")
    for model in SCHEMA["models"]:
        lines.append("")
        if any(type(value) is int for value in SCHEMA.get("defaults", {}).get(model, {}).values()):
            lines.append("@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)")
        lines.extend(["@Serializable", f"data class {TYPES[model]}("])
        lines.extend(field(model, key, kind) for key, kind in fields(model))
        if model == "SessionResponse":
            lines.extend([") {", '    override fun toString(): String = "AuthResponseDto(***)"', "", "    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces)", "}"])
        elif SCHEMA["models"][model].get("extends") == "SessionState":
            lines.extend([") {", "    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces)", "}"])
        elif model in ("Credentials", "CreatedInvitation"):
            lines.extend([") {", f'    override fun toString(): String = "{TYPES[model]}(***)"', "}"])
        else:
            lines.append(")")
    return "\n".join(lines) + "\n"


def wire_type(kind):
    if kind.endswith("?"):
        return wire_type(kind[:-1]) + "?"
    if kind.endswith("[]"):
        return "List<" + wire_type(kind[:-2]) + ">"
    if kind in CASH["models"] or kind in INVESTMENT["models"]:
        return kind + "Dto"
    return {"i64": "Long", "i32": "Int", "String": "String", "bool": "Boolean",
            "JsonObject": "kotlinx.serialization.json.JsonObject",
            "FilterMap": "Map<String, String?>", "IdSet": "Set<String>"}[kind]


def camel(key):
    first, *rest = key.split("_")
    return first + "".join(word.title() for word in rest)


def issue_reasons():
    lines = [HEADER.replace("identity.json", "cash-ledger.json"), "package com.finance.tracker.business.domain", "",
             "internal val cashIssueReasons = mapOf("]
    for code, (message, action) in CASH["issue_reasons"].items():
        label = json.dumps(message, ensure_ascii=False).replace("$", "\\$")
        lines.append(f'    "{code}" to ({label} to "{action}"),')
    return "\n".join(lines + [")", ""])


def wire_models(schema, filename):
    lines = [HEADER.replace("identity.json", filename), "package com.finance.tracker.business.contracts", "",
             "import kotlinx.serialization.SerialName", "import kotlinx.serialization.Serializable"]
    for model, fields in schema["models"].items():
        lines.extend(["", "@Serializable", f"data class {model}Dto("])
        for key, kind in fields.items():
            name = camel(key)
            annotation = f'@SerialName("{key}") ' if name != key else ""
            default = schema["kotlin_defaults"].get(model, {}).get(key)
            tail = f" = {default}" if default else ""
            lines.append(f"    {annotation}val {name}: {wire_type(kind)}{tail},")
        lines.append(")")
        if "idempotency_key" in fields:
            lines[-1] += ' {\n    override fun toString(): String = "' + model + 'Dto(<redacted>)"\n}'
    return "\n".join(lines) + "\n"


def calls(schema=SCHEMA):
    operations = schema["operations"]
    scoped = schema is not SCHEMA
    types = {key: key + "Dto" for key in schema["models"]} if scoped else TYPES
    filename, class_name = ("investment.json", "InvestmentCalls") if schema is INVESTMENT else (
        ("cash-ledger.json", "CashLedgerCalls") if schema is CASH else ("identity.json", "IdentityCalls"))
    header = HEADER.replace("identity.json", filename)
    visibility = "class" if scoped else "internal class"
    used = {types[model] for _, _, request, response in operations.values() for model in (request, response) if model}
    lines = [header, "package com.finance.tracker.client", ""]
    lines.extend(f"import com.finance.tracker.business.contracts.{model}" for model in sorted(used))
    lines.extend(["", f"{visibility} {class_name}(private val http: ClientHttp) {{"])
    for name, (method, path, request, response) in operations.items():
        args = "token: String, workspaceId: String" if scoped else "token: String?"
        headers = 'mapOf("x-ft-workspace-id" to workspaceId)' if scoped else "emptyMap()"
        if name in schema.get("workspace_query", []):
            args += ", encodedWorkspaceId: String"
            path += "?workspace_id=$encodedWorkspaceId"
        if "{event_id}" in path:
            args += ", encodedEventId: String"
            path = path.replace("{event_id}", "$encodedEventId")
        if "{workspace_id}" in path:
            args += ", encodedWorkspaceId: String"
            path = path.replace("{workspace_id}", "$encodedWorkspaceId")
        if "{user_id}" in path:
            args += ", encodedUserId: String"
            path = path.replace("{user_id}", "$encodedUserId")
        for param in ("{invitation_token}", "{token}"):
            if param in path:
                args += ", encodedInvitation: String"
                path = path.replace(param, "$encodedInvitation")
        if request == "ConfirmOnlineImport":
            args += ", key: String"
            headers = 'mapOf("x-ft-workspace-id" to workspaceId, "idempotency-key" to key)'
        body = '"null"' if method == "POST" else None
        if request:
            args += f", body: {types[request]}"
            body = f"clientJson.encodeToString({types[request]}.serializer(), body)"
        payload = f"ClientHttpBody.Json({body})" if body else "null"
        result = types[response]
        session = name == "session"
        output = f"Pair<{result}, Boolean>" if session else result
        lines.extend([f"    suspend fun {camel(name)}({args}): {output} {{",
                      "        val response = http.request(",
                      f'            ClientHttpRequest("{method}", "{path}", token,',
                      f"                {payload}, {headers}),",
                      "        )"])
        extra = " to response.supportsCompatibleReadPages" if session else ""
        read = "readOnlineCashPage(body, response)" if name == "cash_page" else f"readClientResponse({result}.serializer(), response){extra}"
        if schema is INVESTMENT:
            read = f"readClientResponse(OnlineSerializer({result}.serializer()), response)"
        elif name in ("import_context", "remove_import_file"):
            read = "readOnlineImportContext(body.sessionId, response)"
        elif name == "online_import_receipt":
            read = "readSavedImportReceipt(body, response)"
        elif name == "online_import_results":
            read = "readOnlineImportResults(body, response)"
        elif name == "confirm_online_import":
            read = "readImportReceipt(body, response)"
        elif name == "resolve_online_import":
            read = "readImportResolution(body, response)"
        elif name == "online_plan_detail":
            read = "readOnlineDetail(body, response)"
        elif name == "online_plan_summary":
            read = "readOnlineSummary(body, response)"
        elif name == "online_plan_items":
            read = "readOnlineItems(body, response)"
        elif name == "online_plan_processing":
            read = "readOnlineProcessing(body, response)"
        elif name == "create_online_plan":
            read = "readOnlinePlan(body, awaitPreview(http, token, workspaceId, response))"
        elif name == "cancel_import":
            read = "readClosedImport(body.sessionId, response)"
        elif name == "cash_catalog":
            read = "readOnlineCashCatalog(response)"
        elif name == "cash_record":
            read = "readOnlineCashRecord(body.transactionId, response)"
        elif name == "cash_sources":
            read = "readOnlineCashSources(body.projectionId, response)"
        elif name == "cash_members":
            read = "readOnlineCashMembers(response)"
        lines.extend([f"        return {read}", "    }", ""])
    lines[-1] = "}"
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    check = parser.parse_args().check
    stale = []
    for path, content in [(DOMAIN / "CashIssueReasons.kt", issue_reasons()),
                          (CONTRACTS / "IdentityDtos.kt", models()), (CLIENT / "IdentityCalls.kt", calls()),
                          (CONTRACTS / "InvestmentViews.kt", wire_models(INVESTMENT, "investment.json")),
                          (CLIENT / "InvestmentCalls.kt", calls(INVESTMENT)),
                          (CONTRACTS / "CashLedgerViews.kt", wire_models(CASH, "cash-ledger.json")), (CLIENT / "CashLedgerCalls.kt", calls(CASH))]:
        if check:
            if not path.exists() or path.read_text() != content:
                stale.append(path.name)
        else:
            path.write_text(content)
    if stale:
        sys.exit("请从 compose 执行 python3 rust/scripts/gen-identity.py 更新 " + ", ".join(stale))
