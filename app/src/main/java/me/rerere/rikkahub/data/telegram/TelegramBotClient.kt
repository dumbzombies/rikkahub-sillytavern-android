package me.rerere.rikkahub.data.telegram

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Telegram Bot API 客户端 (long-polling getUpdates).
 *
 * 只负责 HTTP 部分: getMe 验证 token / getUpdates 长轮询收消息 / sendMessage 回复.
 * 轮询循环在 TelegramBotService 里用协程跑.
 *
 * 协议参考: https://core.telegram.org/bots/api
 *  - 基址: https://api.telegram.org/bot{token}/
 *  - getUpdates: GET /getUpdates?offset={offset}&timeout=25
 *  - sendMessage: POST /sendMessage {chat_id, text}
 *  - getMe: GET /getMe
 */
class TelegramBotClient(
    private val httpClient: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /** 验证 Bot Token，返回 bot 的 id / username / first_name。 */
    suspend fun getMe(token: String): JsonObject = withContext(Dispatchers.IO) {
        val resp = get("$API_BASE/bot$token/getMe", token = null)
        resp
    }

    /**
     * 长轮询取新消息。
     *  - [offset]: 上一条处理过的 update_id + 1，首次为 0/null。
     *  - [timeout]: 长轮询等待秒数，默认 25，没有消息时挂起最多 25 秒。
     * 返回 updates 数组（可能为空）。
     */
    suspend fun getUpdates(
        token: String,
        offset: Int,
        timeout: Int = 25,
    ): List<JsonObject> = withContext(Dispatchers.IO) {
        val resp = get("$API_BASE/bot$token/getUpdates?offset=$offset&timeout=$timeout&allowed_updates=%5B%22message%22%5D", token)
        val arr = resp["result"]?.jsonArray ?: return@withContext emptyList()
        arr.map { it.jsonObject }
    }

    /**
     * 发送文本消息。
     *  - [chatId]: 接收方聊天 ID（入站消息的 message.chat.id）。
     *  - [text]: 回复文本。
     *  - [replyToMessageId]: 可选，回复哪条消息。
     */
    suspend fun sendMessage(
        token: String,
        chatId: String,
        text: String,
        replyToMessageId: Int? = null,
    ): String = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("chat_id", chatId)
            put("text", text)
            replyToMessageId?.let { put("reply_to_message_id", it) }
        }
        val resp = post("$API_BASE/bot$token/sendMessage", body, token = null)
        resp["message_id"]?.jsonPrimitive?.contentOrNull ?: ""
    }

    // ==================== HTTP 工具 ====================

    private suspend fun get(url: String, token: String?): JsonObject {
        val request = Request.Builder().url(url).get().build()
        val response = httpClient.newCall(request).execute()
        val text = response.body?.string().orEmpty()
        Log.d(TAG, "GET $url -> ${response.code}: ${text.take(500)}")
        if (!response.isSuccessful) throw TelegramApiException(response.code, text)
        return json.parseToJsonElement(text).jsonObject
    }

    private suspend fun post(url: String, body: JsonObject, token: String?): JsonObject {
        val bodyStr = json.encodeToString(JsonObject.serializer(), body)
        val request = Request.Builder().url(url).post(
            bodyStr.toRequestBody("application/json".toMediaType())
        ).build()
        val response = httpClient.newCall(request).execute()
        val text = response.body?.string().orEmpty()
        Log.d(TAG, "POST $url -> ${response.code}: ${text.take(500)}")
        if (!response.isSuccessful) throw TelegramApiException(response.code, text)
        return json.parseToJsonElement(text).jsonObject
    }

    companion object {
        private const val TAG = "TelegramBotClient"
        private const val API_BASE = "https://api.telegram.org"
    }
}

class TelegramApiException(val code: Int, val body: String) :
    RuntimeException("Telegram Bot API $code: ${body.take(500)}")

data class TelegramUpdate(
    val updateId: Int,
    val message: TelegramMessage?,
)

data class TelegramMessage(
    val messageId: Int,
    val chatId: String,
    val fromId: String?,
    val text: String?,
)

/**
 * 把 Telegram getUpdates 的 result 数组解析成 [TelegramUpdate] 列表。
 */
fun parseUpdates(jsonArray: JsonArray): List<TelegramUpdate> {
    return jsonArray.mapNotNull { updateObj ->
        val updateId = updateObj.jsonObject["update_id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return@mapNotNull null
        val messageObj = updateObj.jsonObject["message"]?.jsonObject ?: return@mapNotNull null
        val chatObj = messageObj["chat"]?.jsonObject ?: return@mapNotNull null
        val chatId = chatObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val fromObj = messageObj["from"]?.jsonObject
        val fromId = fromObj?.get("id")?.jsonPrimitive?.contentOrNull
        val text = messageObj["text"]?.jsonPrimitive?.contentOrNull
        TelegramUpdate(
            updateId = updateId,
            message = TelegramMessage(
                messageId = messageObj["message_id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                chatId = chatId,
                fromId = fromId,
                text = text,
            ),
        )
    }
}
