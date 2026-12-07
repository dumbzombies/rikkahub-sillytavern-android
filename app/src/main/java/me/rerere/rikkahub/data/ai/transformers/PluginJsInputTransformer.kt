package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.model.UIMessage
import me.rerere.rikkahub.plugin.provider.PluginToolProvider

class PluginJsInputTransformer(
    private val pluginId: String,
    private val fnName: String,
    private val mgr: PluginToolProvider,
) : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        // Plugin hook is best-effort: any failure leaves messages untouched.
        val result = runCatching {
            val payload = kotlinx.serialization.json.buildJsonArray {
                messages.forEach { add(Json.encodeToJsonElement(it)) }
            }
            mgr.callExport(pluginId, fnName, payload)
        }.getOrNull() ?: return messages
        val value = result.getOrElse { return messages } ?: return messages
        return runCatching {
            Json.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(UIMessage.serializer()), value)
        }.getOrNull() ?: messages
    }
    }
}
