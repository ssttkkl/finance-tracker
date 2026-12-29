package com.finance.tracker

import com.finance.tracker.data.ApiCredentialSnapshot
import com.finance.tracker.data.FinanceApiClient
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class RustResponseFixtures(private val backend: String) {
    private val root = Path.of(requireNotNull(System.getenv("FT_PAGE_FIXTURES"))).resolve(backend)

    fun load(name: String): JsonObject {
        val data = Json.parseToJsonElement(root.resolve("$name.json").readText()).jsonObject
        assertEquals(backend, data.getValue("backend").jsonPrimitive.content)
        return data
    }

    companion object {
        val databases = listOf("sqlite", "postgresql")
    }
}

internal fun FinanceApiClient.forCapturedWorkspace(workspace: String): FinanceApiClient =
    boundTo(ApiCredentialSnapshot("synthetic-admin", "https://api.example.invalid", workspace), workspace)
