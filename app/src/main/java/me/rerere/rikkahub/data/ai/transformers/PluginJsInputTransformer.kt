package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.Json
import me.rerere.ai.core.Message
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.plugin.manager.PluginManager
import me.rerere.rikkahub.plugin.model.PluginManifest

class PluginJsInputTransformer(
    private val pluginId: String,
    private val fnName: String,
    private val mgr: PluginManager,
) : InputMessageTransformer {
    override suspend fun transform(context: ChatTurnContext, messages: List<Message>): List<Message> {
        val result = mgr.callExport(pluginId, fnName, Json.encodeToJsonElement(kotlinx.serialization.serializer<List<Message>>(), messages))
        return result.getOrElse { messages }
            .let { runCatching { Json.decodeFromJsonElement(kotlinx.serialization.serializer<List<Message>>(), it) }.getOrElse { messages } }
    }
}
