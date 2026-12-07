package me.rerere.rikkahub.data.ai.transformers

import android.util.Log
import me.rerere.rikkahub.plugin.loader.PluginLoader
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.plugin.loader.PluginLoader
import kotlinx.serialization.json.put

private const val TAG = "PluginJsInputTransformer"

/**
 * Plugin JS hook that transforms outgoing chat messages.
 *
 * When the current provider is declared by a plugin that has [PluginManifest.providerHook]
 * with a non-null [PluginProviderHook.beforeRequest], this transformer calls the JS function
 * exported by the plugin, passing the serialised message list and replacing it with the
 * returned list.
 */
class PluginJsInputTransformer(
    private val pluginLoader: PluginLoader,
) : InputMessageTransformer {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val providerSetting = ctx.model.findProvider(ctx.settings.providers)
            ?: return messages

        val pluginId = (providerSetting as? ProviderSetting.OpenAI)?.pluginId
            ?: return messages
        if (pluginId.isNullOrBlank()) return messages

        val loaded = pluginLoader.getLoadedPlugin(pluginId) ?: return messages
        val hookFn = loaded.info.manifest.providerHook?.beforeRequest?.takeIf { it.isNotBlank() }
            ?: return messages

        return try {
            val params = buildJsonObject {
                put("messages", JsonInstant.encodeToString(
                    kotlinx.serialization.serializer<List<UIMessage>>(),
                    messages
                ))
            }
            val result = pluginLoader.callExport(pluginId, hookFn, params, timeoutMs = 8000L)
            if (result.isFailure) {
                Log.w(TAG, "plugin JS hook failed: ${result.exceptionOrNull()?.message}")
                return messages
            }
            val el = result.getOrNull() ?: return messages
            val messagesJson = (el as? JsonObject)?.get("messages")?.toString()
                ?: el.toString()
            val transformed = JsonInstant.decodeFromString<List<UIMessage>>(messagesJson)
            if (transformed.isEmpty()) messages else transformed
        } catch (e: Exception) {
            Log.w(TAG, "plugin JS hook error", e)
            messages
        }
    }
}
