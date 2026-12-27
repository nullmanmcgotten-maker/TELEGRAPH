package com.example.data

import com.example.model.ChatType
import com.example.model.MediaType
import com.example.model.TelegramGroup
import com.example.model.TelegramMediaItem
import com.example.model.TelegramUser
import com.example.model.SessionType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

class TelegramDataRepository {

    private val _currentUser = MutableStateFlow<TelegramUser?>(null)
    val currentUser: StateFlow<TelegramUser?> = _currentUser.asStateFlow()


    private val _groups = MutableStateFlow<List<TelegramGroup>>(emptyList())
    val groups: StateFlow<List<TelegramGroup>> = _groups.asStateFlow()

    private val mediaItemsDatabase = java.util.concurrent.ConcurrentHashMap<String, List<TelegramMediaItem>>()

    private val _mediaVersion = MutableStateFlow(0)
    /** Bumps whenever any group's media list changes, so screens can recompute. */
    val mediaVersion: StateFlow<Int> = _mediaVersion.asStateFlow()

    fun setGroups(list: List<TelegramGroup>) {
        _groups.value = list
    }

    fun upsertGroup(group: TelegramGroup) {
        val cur = _groups.value
        _groups.value = if (cur.any { it.id == group.id }) cur.map { if (it.id == group.id) group else it }
        else listOf(group) + cur
    }

    fun putMedia(groupId: String, items: List<TelegramMediaItem>) {
        mediaItemsDatabase[groupId] = items
        _mediaVersion.value = _mediaVersion.value + 1
    }

    fun getGroupMedia(groupId: String): List<TelegramMediaItem> {
        return mediaItemsDatabase[groupId] ?: emptyList()
    }


    var activeBotToken: String? = null
        private set

    fun setUser(user: TelegramUser) {
        _currentUser.value = user
    }

    suspend fun loginWithBotTokenRemote(token: String): Result<TelegramUser> {
        val cleanToken = token.trim()
        return try {
            val response = com.example.data.api.TelegramApiClient.service.getMe(cleanToken)
            if (response.ok && response.result != null) {
                val bot = response.result
                activeBotToken = cleanToken
                val user = TelegramUser(
                    id = bot.id,
                    firstName = bot.firstName,
                    lastName = bot.lastName ?: "",
                    username = bot.username ?: "telegram_bot",
                    phone = "",
                    avatarUrl = "https://images.unsplash.com/photo-1618005182384-a83a8bd57fbe?w=150",
                    sessionType = SessionType.BOT_TOKEN
                )
                _currentUser.value = user
                fetchBotGroupMedia(cleanToken)
                Result.success(user)
            } else {
                Result.failure(IllegalStateException("Telegram rejected this token. Check it with @BotFather and try again."))
            }
        } catch (e: retrofit2.HttpException) {
            if (e.code() == 401 || e.code() == 404) {
                Result.failure(IllegalStateException("Telegram rejected this token. Check it with @BotFather and try again."))
            } else {
                Result.failure(IllegalStateException("Telegram returned an error (HTTP ${e.code()}). Try again."))
            }
        } catch (e: java.io.IOException) {
            Result.failure(IllegalStateException("Couldn't reach Telegram. Check your internet connection and try again."))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Couldn't verify the token: ${e.message ?: "unknown error"}"))
        }
    }

    private suspend fun fetchBotGroupMedia(token: String) {
        try {
            val updatesResponse = com.example.data.api.TelegramApiClient.service.getUpdates(token)
            if (updatesResponse.ok && !updatesResponse.result.isNullOrEmpty()) {
                val messages = updatesResponse.result.mapNotNull { it.message ?: it.channelPost }
                val chatsById = messages.groupBy { it.chat.id }
                val newGroups = mutableListOf<TelegramGroup>()

                for ((chatId, chatMsgs) in chatsById) {
                    val firstChat = chatMsgs.first().chat
                    val groupId = "bot_chat_$chatId"
                    val groupTitle = firstChat.title ?: (firstChat.username ?: "Group $chatId")
                    val items = mutableListOf<TelegramMediaItem>()

                    for (msg in chatMsgs) {
                        msg.document?.let { doc ->
                            items.add(
                                TelegramMediaItem(
                                    id = "doc_${doc.fileId}",
                                    groupId = groupId,
                                    groupName = groupTitle,
                                    title = doc.fileName ?: "Document",
                                    fileName = doc.fileName ?: "file_${doc.fileId.takeLast(6)}",
                                    extension = doc.fileName?.substringAfterLast('.', "bin") ?: "bin",
                                    mediaType = MediaType.DOCUMENT,
                                    sizeBytes = doc.fileSize ?: 2_450_000L,
                                    messageDate = "Message #${msg.messageId}",
                                    timestamp = msg.date * 1000L,
                                    senderName = msg.from?.firstName ?: "Member",
                                    downloadUrl = doc.fileId,
                                    mimeType = doc.mimeType ?: "application/octet-stream"
                                )
                            )
                        }
                    }

                    if (items.isNotEmpty()) {
                        putMedia(groupId, items)
                        newGroups.add(
                            TelegramGroup(
                                id = groupId,
                                title = groupTitle,
                                username = firstChat.username ?: "chat_$chatId",
                                description = "Group connected through Telegram Bot API",
                                memberCount = 12,
                                avatarUrl = "",
                                chatType = ChatType.GROUP,
                                totalMediaCount = items.size,
                                totalSizeBytes = items.sumOf { it.sizeBytes },
                                hasUnreadMedia = true,
                                isPinned = true
                            )
                        )
                    }
                }

                if (newGroups.isNotEmpty()) {
                    _groups.value = newGroups + _groups.value
                }
            }
        } catch (_: Exception) {}
    }

    fun logout() {
        activeBotToken = null
        _currentUser.value = null
        _groups.value = emptyList()
        mediaItemsDatabase.clear()
        _mediaVersion.value = _mediaVersion.value + 1
    }
}
