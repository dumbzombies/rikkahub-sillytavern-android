package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.Serializable

/**
 * Telegram Bot (Bot API over long-polling getUpdates) 配置.
 *
 * Telegram Bot 是当前助手的"Telegram 私聊通道"。每个用户自己去 @BotFather 创建机器人，
 * 拿到 Bot Token 填进来，并填写允许的聊天 ID (allowedUserIds，逗号分隔)，
 * 只有在白名单里的用户发来的私聊消息才会被处理。
 *
 * 字段:
 *  - [enabled]: 总开关. 开启后启动 TelegramBotService 做长轮询.
 *  - [botToken]: 在 @BotFather 创建机器人后获得的 Bot Token.
 *  - [allowedUserIds]: 允许的聊天 ID，逗号分隔，空表示不限制（不建议）。
 */
@Serializable
data class TelegramBotSetting(
    val enabled: Boolean = false,
    val botToken: String = "",
    val allowedUserIds: String = "",
)
