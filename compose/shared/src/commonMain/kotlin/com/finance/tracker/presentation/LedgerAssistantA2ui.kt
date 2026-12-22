package com.finance.tracker.presentation

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedCard
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import dev.ynagai.a2ui.compose.A2uiRenderer
import dev.ynagai.a2ui.compose.A2uiRendererConfig
import dev.ynagai.a2ui.compose.A2uiSurface
import dev.ynagai.a2ui.compose.ComponentRegistry
import dev.ynagai.a2ui.compose.ComponentRenderer
import dev.ynagai.a2ui.core.protocol.A2uiJson
import dev.ynagai.a2ui.core.protocol.Action
import dev.ynagai.a2ui.core.protocol.ActionMessage
import dev.ynagai.a2ui.core.protocol.AgentToRendererMessage
import dev.ynagai.a2ui.core.protocol.CatalogDefinition
import dev.ynagai.a2ui.core.protocol.ComponentDefinition
import dev.ynagai.a2ui.core.protocol.DynamicValue
import dev.ynagai.a2ui.core.protocol.RendererToAgentMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val ledgerAssistantCatalogId = "https://finance-tracker.local/a2ui/ledger-assistant/1"
private const val confirmationComponent = "LedgerConfirmation"
private val ledgerAssistantCatalog = CatalogDefinition(
    catalogId = ledgerAssistantCatalogId,
    protocolVersion = "1.0",
    components = mapOf(confirmationComponent to ComponentDefinition(buildJsonObject { put("type", "object") })),
)

internal fun ledgerAssistantActionContext(
    message: RendererToAgentMessage,
    surfaceId: String,
    actions: Set<String>,
): JsonObject? {
    if (message !is ActionMessage || message.surfaceId != surfaceId ||
        message.sourceComponentId != "root" || message.name !in actions
    ) return null
    return message.context
}

internal class LedgerAssistantCardContent(
    val data: JsonObject,
    private val send: (String, JsonObject?) -> Unit,
) {
    fun dispatch(name: String, fields: JsonObject? = null) = send(name, fields)
}

@Composable
internal fun LedgerAssistantConfirmationSurface(
    modifier: Modifier = Modifier,
    data: JsonObject,
    identity: String,
    actions: Map<String, (JsonObject, () -> Boolean) -> Unit>,
    enabled: Boolean = true,
    content: @Composable (LedgerAssistantCardContent) -> Unit,
) = key(identity) {
    @OptIn(ExperimentalUuidApi::class)
    val surfaceId = remember { Uuid.random().toString() }
    val current = rememberUpdatedState(content)
    val currentActions = rememberUpdatedState(actions)
    val actionEnabled = rememberUpdatedState(enabled)
    val mounted = remember { androidx.compose.runtime.mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { mounted.value = false } }
    val registry = remember {
        ComponentRegistry(mapOf(confirmationComponent to ComponentRenderer { scope, surfaceModifier ->
            val payload = scope.property("data") as? JsonObject ?: return@ComponentRenderer
            val card = LedgerAssistantCardContent(payload) { name, fields ->
                val action = scope.action("action_$name") as? Action.Event
                if (action != null) {
                    scope.dispatch(if (fields == null) action else Action.Event(
                        action.event.copy(context = fields.mapValues { DynamicValue.Literal(it.value) }),
                    ))
                }
            }
            OutlinedCard(surfaceModifier.fillMaxWidth()) { current.value(card) }
        }))
    }
    val names = actions.keys
    val update = remember(surfaceId, data, names) {
        val component = buildJsonObject {
            put("id", "root")
            put("component", confirmationComponent)
            put("data", data)
            names.forEach { action ->
                put("action_$action", buildJsonObject {
                    put("event", buildJsonObject { put("name", action) })
                })
            }
        }
        ledgerAssistantA2uiMessage("updateComponents", buildJsonObject {
            put("surfaceId", surfaceId)
            put("components", JsonArray(listOf(component)))
        })
    }
    val renderer = remember(surfaceId) {
        val create = ledgerAssistantA2uiMessage("createSurface", buildJsonObject {
            put("surfaceId", surfaceId)
            put("catalogId", ledgerAssistantCatalogId)
        })
        val config = A2uiRendererConfig.Default.withCatalogs(listOf(ledgerAssistantCatalog))
        A2uiRenderer(config).apply { applyAll(listOf(create, update)) }
    }
    LaunchedEffect(renderer, update) {
        renderer.applyAll(listOf(update))
    }
    A2uiSurface(renderer, surfaceId, registry, modifier = modifier.fillMaxWidth().testTag("assistant.business-card"),
        onMessage = { message ->
            val callbacks = currentActions.value
            val context = ledgerAssistantActionContext(message, surfaceId, callbacks.keys)
            if (mounted.value && actionEnabled.value && context != null && message is ActionMessage) callbacks.getValue(message.name)(context) { mounted.value }
        },
    )
}

private fun ledgerAssistantA2uiMessage(name: String, value: JsonObject): AgentToRendererMessage =
    A2uiJson.strict.decodeFromJsonElement(AgentToRendererMessage.serializer(), buildJsonObject {
        put("version", "v1.0")
        put(name, value)
    })
