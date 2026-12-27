package com.example.data.tdlib

import com.example.data.TelegramDataRepository
import com.example.model.ChatType
import com.example.model.MediaType
import com.example.model.TelegramGroup
import com.example.model.TelegramMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.drinkless.tdlib.TdApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Real chats and media from the signed-in Telegram account, through TDLib. */
class TdlibMediaSource(
    private val td: TdlibAuthManager,
    private val repository: TelegramDataRepository,
    private val scope: CoroutineScope
) {
    private class Paging(
        val next: LongArray = LongArray(FILTER_COUNT),
        val done: BooleanArray = BooleanArray(FILTER_COUNT),
        var items: List<TelegramMediaItem> = emptyList()
    )

    private val paging = java.util.concurrent.ConcurrentHashMap<String, Paging>()
    private val titles = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private val limiter = Semaphore(8)

    private val _loadingChats = MutableStateFlow(false)
    val loadingChats: StateFlow<Boolean> = _loadingChats.asStateFlow()

    private val _loadingMedia = MutableStateFlow(false)
    val loadingMedia: StateFlow<Boolean> = _loadingMedia.asStateFlow()

    private val _hasMore = MutableStateFlow(false)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun clearError() { _error.value = null }

    fun reset() {
        synchronized(paging) { paging.clear() }
        titles.clear()
        _hasMore.value = false
    }

    suspend fun loadChats() {
        _loadingChats.value = true
        _error.value = null
        try {
            try {
                val load = TdApi.LoadChats()
                load.chatList = TdApi.ChatListMain()
                load.limit = 200
                td.call(load)
            } catch (e: TdRequestException) {
                if (e.code != 404) throw e // 404 = everything already loaded
            }
            val get = TdApi.GetChats()
            get.chatList = TdApi.ChatListMain()
            get.limit = 200
            val ids = td.call(get).chatIds
            val groups = coroutineScope {
                ids.map { id -> async { limiter.withPermit { runCatching { loadGroup(id) }.getOrNull() } } }.awaitAll()
            }.filterNotNull()
            val sorted = groups.sortedWith(compareByDescending<Pair<TelegramGroup, Long>> { it.first.isPinned }.thenByDescending { it.second }).map { it.first }
            repository.setGroups(sorted)
            fetchAvatars(sorted)
        } catch (e: Exception) {
            _error.value = "Couldn't load your chats: ${TdErrors.friendly(e.message.orEmpty())}"
        } finally {
            _loadingChats.value = false
        }
    }

    /** Returns the group plus its sort order, or null for chats that aren't groups/channels. */
    private suspend fun loadGroup(chatId: Long): Pair<TelegramGroup, Long>? {
        val chat = td.call(TdApi.GetChat().also { it.chatId = chatId })
        val group = buildGroup(chat) ?: return null
        val pos = chat.positions?.firstOrNull { it.list is TdApi.ChatListMain }
        return group.copy(isPinned = pos?.isPinned == true, hasUnreadMedia = chat.unreadCount > 0) to (pos?.order ?: 0L)
    }

    private suspend fun buildGroup(chat: TdApi.Chat): TelegramGroup? {
        titles[chat.id] = chat.title
        val type = chat.type
        var username = ""
        var members = -1
        val kind: ChatType
        when (type) {
            is TdApi.ChatTypeSupergroup -> {
                kind = if (type.isChannel) ChatType.CHANNEL else ChatType.SUPERGROUP
                runCatching {
                    val sg = td.call(TdApi.GetSupergroup().also { it.supergroupId = type.supergroupId })
                    username = sg.usernames?.activeUsernames?.firstOrNull().orEmpty()
                    members = sg.memberCount
                }
            }
            is TdApi.ChatTypeBasicGroup -> {
                kind = ChatType.GROUP
                runCatching {
                    members = td.call(TdApi.GetBasicGroup().also { it.basicGroupId = type.basicGroupId }).memberCount
                }
            }
            else -> return null
        }
        return TelegramGroup(
            id = groupId(chat.id),
            title = chat.title.ifBlank { "Untitled" },
            username = username,
            description = "",
            memberCount = members,
            avatarUrl = "",
            chatType = kind,
            totalMediaCount = -1,
            totalSizeBytes = 0L,
            hasUnreadMedia = chat.unreadCount > 0
        ).also { avatarFiles[it.id] = chat.photo?.small?.id ?: 0 }
    }

    private val avatarFiles = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun fetchAvatars(groups: List<TelegramGroup>) {
        scope.launch(Dispatchers.IO) {
            groups.forEach { g ->
                val fileId = avatarFiles[g.id] ?: 0
                if (fileId == 0) return@forEach
                launch {
                    val path = downloadSmall(fileId) ?: return@launch
                    repository.groups.value.firstOrNull { it.id == g.id }?.let {
                        repository.upsertGroup(it.copy(avatarUrl = "file://$path"))
                    }
                }
            }
        }
    }

    private suspend fun downloadSmall(fileId: Int): String? = limiter.withPermit {
        try {
            val req = TdApi.DownloadFile()
            req.fileId = fileId
            req.priority = 1
            req.offset = 0L
            req.limit = 0L
            req.synchronous = true
            val f = td.call(req)
            if (f.local?.isDownloadingCompleted == true) f.local.path.takeIf { it.isNotEmpty() } else null
        } catch (_: Exception) {
            null
        }
    }

    /** Looks up a public channel/group by @name or t.me link and adds it to the list. */
    suspend fun resolvePublic(input: String): Result<TelegramGroup> {
        val target = TgLinks.parse(input)
        val name = when (target) {
            is TgTarget.Username -> target.name
            TgTarget.PrivateLink -> return Result.failure(IllegalStateException(
                "That's a private invite link. Join the group in Telegram first and it will show up in your list."))
            TgTarget.Invalid -> return Result.failure(IllegalStateException(
                "Enter a public @username or a t.me link, like @durov or t.me/durov."))
        }
        return try {
            val chat = td.call(TdApi.SearchPublicChat().also { it.username = name })
            val g = buildGroup(chat) ?: return Result.failure(IllegalStateException(
                "@$name is a person or bot, not a channel or group."))
            val withName = if (g.username.isEmpty()) g.copy(username = name) else g
            repository.upsertGroup(withName)
            fetchAvatars(listOf(withName))
            Result.success(withName)
        } catch (e: TdRequestException) {
            Result.failure(IllegalStateException(
                if (e.code == 400 || e.code == 404) "No public channel or group with the username @$name."
                else TdErrors.friendly(e.message)))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Couldn't look that up: ${e.message ?: "unknown error"}"))
        }
    }

    /**
     * Loads every file newer than [sinceMs] (0 = the whole history), paging until the cutoff or the
     * start of the chat is reached. With [reset] false it continues where a stopped load left off.
     */
    suspend fun loadMedia(group: TelegramGroup, sinceMs: Long, reset: Boolean = true) {
        val p: Paging = synchronized(paging) {
            val existing = paging[group.id]
            if (reset || existing == null) Paging().also { paging[group.id] = it } else existing
        }
        if (reset) {
            repository.putMedia(group.id, emptyList())
            _hasMore.value = false
        }
        _loadingMedia.value = true
        _error.value = null
        try {
            val sinceSec = if (sinceMs > 0) sinceMs / 1000L else 0L
            while (p.done.any { !it }) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                fetchPage(group, p, sinceSec)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _error.value = "Couldn't load files: ${TdErrors.friendly(e.message.orEmpty())}"
        } finally {
            _hasMore.value = p.done.any { !it }
            _loadingMedia.value = false
        }
    }

    private suspend fun fetchPage(group: TelegramGroup, p: Paging, sinceSec: Long) {
        val chatId = chatIdOf(group)
        val fresh = coroutineScope {
            (0 until FILTER_COUNT).filter { !p.done[it] }.map { i ->
                async {
                    val req = TdApi.SearchChatMessages()
                    req.chatId = chatId
                    req.query = ""
                    req.fromMessageId = p.next[i]
                    req.offset = 0
                    req.limit = PAGE
                    req.filter = filterFor(i)
                    val res = td.call(req)
                    val msgs = res.messages?.toList().orEmpty()
                    p.next[i] = res.nextFromMessageId
                    val reachedCutoff = sinceSec > 0 && msgs.isNotEmpty() && msgs.last().date < sinceSec
                    if (res.nextFromMessageId == 0L || msgs.isEmpty() || reachedCutoff) p.done[i] = true
                    if (sinceSec > 0) msgs.filter { it.date >= sinceSec } else msgs
                }
            }.awaitAll().flatten()
        }
        val known = p.items.map { it.id }.toSet()
        val mapped = fresh.mapNotNull { toItem(group, it) }.filter { it.id !in known }
        synchronized(p) {
            p.items = (p.items + mapped).distinctBy { it.id }.sortedByDescending { it.timestamp }
            repository.putMedia(group.id, p.items)
        }
        fetchThumbnails(group, mapped)
    }

    private fun fetchThumbnails(group: TelegramGroup, items: List<TelegramMediaItem>) {
        scope.launch(Dispatchers.IO) {
            items.forEach { item ->
                val fileId = thumbFiles[item.id] ?: return@forEach
                launch {
                    val path = downloadSmall(fileId) ?: return@launch
                    val p = synchronized(paging) { paging[group.id] } ?: return@launch
                    synchronized(p) {
                        p.items = p.items.map { if (it.id == item.id) it.copy(thumbnailUrl = "file://$path") else it }
                    }
                    synchronized(p) {
                        repository.putMedia(group.id, p.items)
                    }
                }
            }
        }
    }

    private val thumbFiles = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun toItem(group: TelegramGroup, m: TdApi.Message): TelegramMediaItem? {
        val id = "${group.id}_${m.id}"
        val sender = m.authorSignature?.takeIf { it.isNotBlank() } ?: group.title
        val ts = m.date * 1000L
        val date = SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(ts))
        fun build(
            file: TdApi.File, caption: String?, name: String?, fallback: String, mime: String?,
            type: MediaType, duration: Int? = null, res: String? = null, thumb: Int? = null
        ): TelegramMediaItem {
            val fileName = name?.takeIf { it.isNotBlank() } ?: "$fallback"
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val finalType = if (type == MediaType.DOCUMENT) classify(ext, mime) else type
            if (thumb != null && thumb != 0) thumbFiles[id] = thumb
            return TelegramMediaItem(
                id = id, groupId = group.id, groupName = group.title,
                title = caption?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }?.take(120) ?: fileName,
                fileName = fileName, extension = ext, mediaType = finalType,
                sizeBytes = if (file.size > 0) file.size else file.expectedSize,
                messageDate = date, timestamp = ts, senderName = sender,
                downloadUrl = "", thumbnailUrl = null, durationSeconds = duration, resolution = res,
                mimeType = mime ?: "application/octet-stream", tdFileId = file.id
            )
        }
        return when (val c = m.content) {
            is TdApi.MessagePhoto -> {
                val sizes = c.photo?.sizes ?: return null
                val biggest = sizes.maxByOrNull { it.width.toLong() * it.height } ?: return null
                val small = sizes.filter { it.width >= 300 }.minByOrNull { it.width } ?: biggest
                build(biggest.photo, c.caption?.text, null, "photo_${m.id}.jpg", "image/jpeg",
                    MediaType.PHOTO, res = "${biggest.width}x${biggest.height}", thumb = small.photo.id)
            }
            is TdApi.MessageVideo -> {
                val v = c.video ?: return null
                build(v.video, c.caption?.text, v.fileName, "video_${m.id}.mp4", v.mimeType, MediaType.VIDEO,
                    duration = v.duration, res = "${v.width}x${v.height}", thumb = thumbId(v.thumbnail))
            }
            is TdApi.MessageDocument -> {
                val d = c.document ?: return null
                build(d.document, c.caption?.text, d.fileName, "file_${m.id}", d.mimeType, MediaType.DOCUMENT,
                    thumb = thumbId(d.thumbnail))
            }
            is TdApi.MessageAudio -> {
                val a = c.audio ?: return null
                val nice = listOfNotNull(a.performer?.takeIf { it.isNotBlank() }, a.title?.takeIf { it.isNotBlank() }).joinToString(" - ")
                build(a.audio, c.caption?.text?.takeIf { it.isNotBlank() } ?: nice.ifBlank { null }, a.fileName,
                    "audio_${m.id}.mp3", a.mimeType, MediaType.AUDIO, duration = a.duration, thumb = thumbId(a.albumCoverThumbnail))
            }
            else -> null
        }
    }

    private fun thumbId(t: TdApi.Thumbnail?): Int? {
        if (t == null) return null
        val f = t.format
        val ok = f is TdApi.ThumbnailFormatJpeg || f is TdApi.ThumbnailFormatPng || f is TdApi.ThumbnailFormatWebp
        return if (ok) t.file?.id else null
    }

    companion object {
        private const val FILTER_COUNT = 4
        private const val PAGE = 100

        fun groupId(chatId: Long) = "tg_$chatId"
        fun chatIdOf(group: TelegramGroup): Long = group.id.removePrefix("tg_").toLong()

        private fun filterFor(i: Int): TdApi.SearchMessagesFilter = when (i) {
            0 -> TdApi.SearchMessagesFilterPhoto()
            1 -> TdApi.SearchMessagesFilterVideo()
            2 -> TdApi.SearchMessagesFilterDocument()
            else -> TdApi.SearchMessagesFilterAudio()
        }

        fun classify(ext: String, mime: String?): MediaType = when {
            ext == "apk" || ext == "xapk" || ext == "apks" -> MediaType.APK
            ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz") -> MediaType.ARCHIVE
            mime?.startsWith("video/") == true -> MediaType.VIDEO
            mime?.startsWith("audio/") == true -> MediaType.AUDIO
            mime?.startsWith("image/") == true -> MediaType.PHOTO
            else -> MediaType.DOCUMENT
        }
    }
}
