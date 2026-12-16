"""从 ft-contracts 生成 Compose 身份请求、响应和调用。"""
import argparse
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
CONTRACTS = ROOT.parent / "business-contracts/src/commonMain/kotlin/com/finance/tracker/business/contracts"
CLIENT = ROOT.parent / "client-operations/src/commonMain/kotlin/com/finance/tracker/client"
SCHEMA = json.loads((ROOT / "crates/ft-contracts/identity.json").read_text())
HEADER = "// 由 compose/rust/scripts/gen-identity.py 生成，请修改 ft-contracts/identity.json。"
TYPES = {
    "String": "String", "bool": "Boolean", "Role": "Role", "UserSummary": "UserDto",
    "WorkspaceSummary": "WorkspaceDto", "SessionState": "SessionDto",
    "SessionResponse": "AuthResponseDto", "Credentials": "CredentialsDto",
    "Acknowledgement": "AcknowledgementDto",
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
    if " = " in kotlin and not kind.endswith("?"):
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
        lines.extend(["", "@Serializable", f"data class {TYPES[model]}("])
        lines.extend(field(model, key, kind) for key, kind in fields(model))
        if model == "SessionResponse":
            lines.extend([") {", '    override fun toString(): String = "AuthResponseDto(***)"', "", "    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces)", "}"])
        elif model == "Credentials":
            lines.extend([") {", '    override fun toString(): String = "CredentialsDto(***)"', "}"])
        else:
            lines.append(")")
    return "\n".join(lines) + "\n"


def calls():
    operations = SCHEMA["operations"]
    used = {TYPES[model] for _, _, request, response in operations.values() for model in (request, response) if model}
    lines = [HEADER, "package com.finance.tracker.client", ""]
    lines.extend(f"import com.finance.tracker.business.contracts.{model}" for model in sorted(used))
    lines.extend(["", "internal class IdentityCalls(private val http: ClientHttp) {"])
    for name, (method, path, request, response) in operations.items():
        args = "token: String?"
        body = '"null"' if method == "POST" else None
        if request:
            args += f", body: {TYPES[request]}"
            body = f"clientJson.encodeToString({TYPES[request]}.serializer(), body)"
        payload = f"ClientHttpBody.Json({body})" if body else "null"
        result = TYPES[response]
        session = name == "session"
        output = f"Pair<{result}, Boolean>" if session else result
        lines.extend([f"    suspend fun {name}({args}): {output} {{",
                      "        val response = http.request(",
                      f'            ClientHttpRequest("{method}", "{path}", token,',
                      f"                {payload}, emptyMap()),",
                      "        )"])
        extra = " to response.supportsCompatibleReadPages" if session else ""
        lines.extend([f"        return readClientResponse({result}.serializer(), response){extra}", "    }", ""])
    lines[-1] = "}"
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    check = parser.parse_args().check
    stale = []
    for path, content in [(CONTRACTS / "IdentityDtos.kt", models()), (CLIENT / "IdentityCalls.kt", calls())]:
        if check:
            if not path.exists() or path.read_text() != content:
                stale.append(path.name)
        else:
            path.write_text(content)
    if stale:
        sys.exit("请从 compose 执行 python3 rust/scripts/gen-identity.py 更新 " + ", ".join(stale))
