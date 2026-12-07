package me.rerere.rikkahub.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.TelegramBotSetting
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramApiException
import me.rerere.rikkahub.data.telegram.parseUpdates
import me.rerere.rikkahub.utils.l10n
import okhttp3.OkHttpClient
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid

/**
 * Telegram Bot 后台长轮询服务.
 *
 * 设计: Telegram bot 是当前助手的"Telegram 私聊通道"。收到私聊消息后，
 * 检查发送者 chat id 是否在白名单 [TelegramBotSetting.allowedUserIds] 里，
 * 在白名单内则复用助手最近会话，调 chatService.sendMessage 触发 AI，
 * 等生成完成，把回复通过 sendMessage 发回 Telegram。
 *
 * 流程:
 *  1. 读 setting (enabled, botToken, allowedUserIds)
 *  2. getMe(token) 验证 token
 *  3. 循环 getUpdates(offset, timeout=25) 长轮询
 *  4. 对每条消息：白名单校验 → handleInboundMessage → sendMessage 回复
 *  5. 追进 offset，继续下一轮
 */
class TelegramBotService : Service(), KoinComponent {
    private val settingsStore: SettingsStore by inject()
    private val conversationRepository: ConversationRepository by inject()
    private val chatService: ChatService by inject()
    private val client: TelegramBotClient by inject()
    private val okHttpClient: OkHttpClient by inject()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    @Volatile
    private var alive = false
    @Volatile
    private var offset = 0
    private var pollJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        if (!alive) {
            scope.launch { pollLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        alive = false
        pollJob?.cancel()
        scope.cancel()
    }

    // ==================== 轮询主循环 ====================

    private suspend fun pollLoop() {
        val setting = settingsStore.settingsFlow.first().telegramBotSetting
        if (!setting.enabled || setting.botToken.isBlank()) {
            Log.w(TAG, "disabled or missing botToken, stopping")
            stopSelf()
            return
        }
        try {
            // 验证 token
            client.getMe(setting.botToken)
            Log.i(TAG, "Telegram bot token verified")
        } catch (e: Exception) {
            Log.e(TAG, "token verification failed: ${e.message}", e)
            stopSelf()
            return
        }

        alive = true
        while (alive) {
            try {
                val setting2 = settingsStore.settingsFlow.first().telegramBotSetting
                if (!setting2.enabled || setting2.botToken.isBlank()) {
                    alive = false
                    stopSelf()
                    return
                }
                val rawUpdates = client.getUpdates(setting2.botToken, offset)
                val jsonArray = kotlinx.serialization.json.JsonArray(rawUpdates.map { it })
                val updates = parseUpdates(jsonArray)
                for (update in updates) {
                    if (!alive) break
                    offset = update.updateId + 1
                    val msg = update.message ?: continue
                    if (msg.text.isNullOrBlank() || msg.chatId.isBlank()) continue
                    handleInboundMessage(setting2, msg.chatId, msg.fromId, msg.text)
                }
            } catch (e: TelegramApiException) {
                Log.e(TAG, "getUpdates failed: ${e.code} ${e.body}", e)
                delay(5000)
            } catch (e: Exception) {
                Log.e(TAG, "poll error: ${e.message}", e)
                delay(5000)
            }
        }
    }

    // ==================== 消息处理 ====================

    private suspend fun handleInboundMessage(
        setting: TelegramBotSetting,
        chatId: String,
        fromId: String?,
        text: String,
    ) {
        // 白名单校验
        if (!isAllowed(setting, chatId)) {
            Log.w(TAG, "message from non-whitelisted chat id=$chatId fromId=$fromId, ignored")
            return
        }

        Log.i(TAG, "Telegram from chat=$chatId from=$fromId content=${text.take(80)}")

        val cleanText = text.trim().ifBlank { return }
        val reply = handleAI(cleanText)
        if (reply.isBlank()) return

        try {
            val s = settingsStore.settingsFlow.first().telegramBotSetting
            client.sendMessage(s.botToken, chatId, reply)
            Log.i(TAG, "replied to chat=$chatId len=${reply.length}")
        } catch (e: TelegramApiException) {
            Log.e(TAG, "send reply failed: ${e.code} ${e.body}", e)
        }
    }

    /** 是否允许该 chat id：白名单为空时拒绝所有（安全优先）；非空时匹配。 */
    private fun isAllowed(setting: TelegramBotSetting, chatId: String): Boolean {
        if (setting.allowedUserIds.isBlank()) return false
        return setting.allowedUserIds.split(",").map { it.trim() }.any { it == chatId }
    }

    /** 把一条 Telegram 消息转给当前助手处理，等待 AI 生成完成，返回回复文本。 */
    private suspend fun handleAI(text: String): String {
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getCurrentAssistant()

        val recent = conversationRepository.getRecentConversations(assistant.id, limit = 1)
        val conversationId = recent.firstOrNull()?.id ?: Uuid.random()

        chatService.addConversationReference(conversationId)
        try {
            if (chatService.getConversationFlow(conversationId).value.messageNodes.isEmpty()) {
                val existing = conversationRepository.getConversationById(conversationId)
                if (existing != null) {
                    chatService.updateConversationState(conversationId) { existing }
                } else {
                    chatService.updateConversationState(conversationId) {
                        me.rerere.rikkahub.data.model.Conversation.ofId(
                            id = conversationId,
                            assistantId = assistant.id,
                            newConversation = true,
                        )
                    }
                }
            }

            chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text(text)),
                answer = true,
            )

            val success = withTimeoutOrNull(REPLY_TIMEOUT_MS) {
                chatService.generationDoneFlow.first { it == conversationId }
            }
            if (success == null) {
                return l10n("（思考超时，请稍后再试）", "(Thinking timed out. Please try again later.)")
            }

            val conversation = chatService.getConversationFlow(conversationId).value
            val lastAssistant = conversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
            val replyText = lastAssistant?.parts
                ?.filterIsInstance<UIMessagePart.Text>()
                ?.joinToString("\n") { it.text }
                ?.trim()
            return replyText?.takeIf { it.isNotBlank() } ?: l10n("（无回复）", "(No reply)")
        } finally {
            chatService.removeConversationReference(conversationId)
        }
    }

    // ==================== 前台服务通知 ====================

    private fun startForegroundCompat() {
        val notification: Notification = NotificationCompat.Builder(this, CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.telegram_bot_notification_running_title))
            .setContentText(getString(R.string.telegram_bot_notification_running_text))
            .setSmallIcon(R.drawable.ic_stat_rikkahub)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } catch (e: Exception) {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "TelegramBotService"
        private const val NOTIFICATION_ID = 20012
        private const val REPLY_TIMEOUT_MS = 120_000L

        fun start(context: Context) {
            val intent = Intent(context, TelegramBotService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (_: Exception) {
                try {
                    context.startService(intent)
                } catch (_: Exception) {
                }
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, TelegramBotService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
