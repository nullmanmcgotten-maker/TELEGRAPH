package com.example.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.BatchDownloadManager
import com.example.data.TelegramDataRepository
import com.example.data.tdlib.AuthInput
import com.example.data.tdlib.TdlibAuthManager
import com.example.data.tdlib.TdlibAuthState
import com.example.model.DownloadTask
import com.example.model.LocalDownloadedFile
import com.example.model.MediaType
import com.example.model.TelegramGroup
import com.example.model.TelegramMediaItem
import com.example.model.TelegramUser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AppScreen {
    AUTH,
    GROUPS,
    GROUP_EXPLORER,
    DOWNLOAD_QUEUE,
    DOWNLOADED_FILES,
    SETTINGS
}

enum class SizeFilter(val label: String) {
    ALL("Any Size"),
    UNDER_10MB("< 10 MB"),
    FROM_10_TO_100MB("10 - 100 MB"),
    OVER_100MB("> 100 MB")
}

enum class SortMode(val label: String) {
    DATE_NEWEST("Newest First"),
    DATE_OLDEST("Oldest First"),
    SIZE_LARGEST("Largest First"),
    SIZE_SMALLEST("Smallest First"),
    NAME("Name A-Z")
}

class TeleGrabViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = TelegramDataRepository()
    private val tdlibManager = TdlibAuthManager(application.applicationContext)
    private val downloadManager = BatchDownloadManager(application.applicationContext, tdlibManager)
    private val mediaSource = com.example.data.tdlib.TdlibMediaSource(tdlibManager, repository, viewModelScope)
    val loadingChats: StateFlow<Boolean> = mediaSource.loadingChats
    val loadingMedia: StateFlow<Boolean> = mediaSource.loadingMedia
    val hasMoreMedia: StateFlow<Boolean> = mediaSource.hasMore
    val sourceError: StateFlow<String?> = mediaSource.error

    val currentUser: StateFlow<TelegramUser?> = repository.currentUser
    val groups: StateFlow<List<TelegramGroup>> = repository.groups
    val tdlibAuthState: StateFlow<TdlibAuthState> = tdlibManager.authState
    val tdlibBusy: StateFlow<Boolean> = tdlibManager.busy
    val tdlibError: StateFlow<String?> = tdlibManager.error

    val downloadTasks: StateFlow<List<DownloadTask>> = downloadManager.tasks
    val completedFiles: StateFlow<List<LocalDownloadedFile>> = downloadManager.completedFiles

    // Navigation
    private val _currentScreen = MutableStateFlow(
        if (currentUser.value != null) AppScreen.GROUPS else AppScreen.AUTH
    )
    val currentScreen: StateFlow<AppScreen> = _currentScreen.asStateFlow()

    // Screen stack for back navigation
    private val screenStack = mutableListOf<AppScreen>()

    init {
        // Resume a saved Telegram session (or start the phone sign-in) as soon as the app opens.
        tdlibManager.start()
        viewModelScope.launch {
            tdlibManager.authState.collect { state ->
                if (state is TdlibAuthState.Authenticated) {
                    repository.setUser(state.user)
                    screenStack.clear()
                    _currentScreen.value = AppScreen.GROUPS
                    showToast("Signed in as ${state.user.displayName}")
                    launch { mediaSource.loadChats() }
                }
            }
        }
    }

    // Current selected group
    private val _selectedGroup = MutableStateFlow<TelegramGroup?>(null)
    val selectedGroup: StateFlow<TelegramGroup?> = _selectedGroup.asStateFlow()

    // Filters for group explorer
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedMediaType = MutableStateFlow(MediaType.ALL)
    val selectedMediaType: StateFlow<MediaType> = _selectedMediaType.asStateFlow()

    private val _sizeFilter = MutableStateFlow(SizeFilter.ALL)
    val sizeFilter: StateFlow<SizeFilter> = _sizeFilter.asStateFlow()

    private val _sortMode = MutableStateFlow(SortMode.DATE_NEWEST)
    val sortMode: StateFlow<SortMode> = _sortMode.asStateFlow()

    private val _isGridView = MutableStateFlow(false)
    val isGridView: StateFlow<Boolean> = _isGridView.asStateFlow()

    // Multi-selection set
    private val _selectedItemIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemIds: StateFlow<Set<String>> = _selectedItemIds.asStateFlow()

    // Notification toast / message
    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    // Preview item in dialog
    private val _previewItem = MutableStateFlow<TelegramMediaItem?>(null)
    val previewItem: StateFlow<TelegramMediaItem?> = _previewItem.asStateFlow()

    // Filtered media items flow
    val currentGroupMedia: StateFlow<List<TelegramMediaItem>> = combine(
        _selectedGroup,
        _searchQuery,
        _selectedMediaType,
        _sizeFilter,
        combine(_sortMode, @OptIn(kotlinx.coroutines.FlowPreview::class) repository.mediaVersion.debounce(200)) { sort, _ -> sort }
    ) { group, query, type, size, sort ->
        if (group == null) return@combine emptyList<TelegramMediaItem>()
        var items = repository.getGroupMedia(group.id).distinctBy { it.id }

        // Type filter
        if (type != MediaType.ALL) {
            items = items.filter { it.mediaType == type }
        }

        // Query filter
        if (query.isNotBlank()) {
            val q = query.trim().lowercase()
            items = items.filter {
                it.title.lowercase().contains(q) ||
                it.fileName.lowercase().contains(q) ||
                it.senderName.lowercase().contains(q)
            }
        }

        // Size filter
        items = when (size) {
            SizeFilter.ALL -> items
            SizeFilter.UNDER_10MB -> items.filter { it.sizeBytes < 10_000_000L }
            SizeFilter.FROM_10_TO_100MB -> items.filter { it.sizeBytes in 10_000_000L..100_000_000L }
            SizeFilter.OVER_100MB -> items.filter { it.sizeBytes > 100_000_000L }
        }

        // Sort
        when (sort) {
            SortMode.DATE_NEWEST -> items.sortedByDescending { it.timestamp }
            SortMode.DATE_OLDEST -> items.sortedBy { it.timestamp }
            SortMode.SIZE_LARGEST -> items.sortedByDescending { it.sizeBytes }
            SortMode.SIZE_SMALLEST -> items.sortedBy { it.sizeBytes }
            SortMode.NAME -> items.sortedBy { it.fileName.lowercase() }
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // Selection metrics (count & total size)
    val selectionMetrics: StateFlow<Pair<Int, Long>> = combine(
        currentGroupMedia,
        _selectedItemIds
    ) { items, selectedIds ->
        val selectedItems = items.filter { it.id in selectedIds }
        val count = selectedItems.size
        val totalBytes = selectedItems.sumOf { it.sizeBytes }
        Pair(count, totalBytes)
    }.stateIn(viewModelScope, SharingStarted.Lazily, Pair(0, 0L))

    fun navigateTo(screen: AppScreen) {
        if (_currentScreen.value != screen) {
            screenStack.add(_currentScreen.value)
            _currentScreen.value = screen
        }
    }

    fun navigateBack(): Boolean {
        if (screenStack.isNotEmpty()) {
            val prev = screenStack.removeAt(screenStack.size - 1)
            _currentScreen.value = prev
            return true
        }
        return false
    }

    fun openGroup(group: TelegramGroup) {
        _selectedGroup.value = group
        _selectedItemIds.value = emptySet()
        _searchQuery.value = ""
        _selectedMediaType.value = MediaType.ALL
        _sizeFilter.value = SizeFilter.ALL
        navigateTo(AppScreen.GROUP_EXPLORER)
        startLoading(reset = true)
    }

    private val _timeRange = MutableStateFlow(com.example.model.TimeRange.MONTH)
    val timeRange: StateFlow<com.example.model.TimeRange> = _timeRange.asStateFlow()
    private var loadJob: kotlinx.coroutines.Job? = null

    private fun startLoading(reset: Boolean) {
        val group = _selectedGroup.value ?: return
        if (!group.id.startsWith("tg_")) return
        loadJob?.cancel()
        val since = _timeRange.value.sinceMillis()
        loadJob = viewModelScope.launch { mediaSource.loadMedia(group, since, reset) }
    }

    fun setTimeRange(range: com.example.model.TimeRange) {
        if (_timeRange.value == range) return
        _timeRange.value = range
        _selectedItemIds.value = emptySet()
        startLoading(reset = true)
    }

    /** Stops a long load; what's been found so far stays usable. */
    fun stopLoading() {
        loadJob?.cancel()
    }

    /** Continues a stopped load from where it left off. */
    fun loadMoreMedia() = startLoading(reset = false)

    private val crashFile = java.io.File(application.filesDir, "last_crash.txt")
    private val _lastCrash = MutableStateFlow<String?>(
        runCatching { crashFile.takeIf { it.exists() }?.readText() }.getOrNull()
    )
    /** Stack trace of the previous crash, if the app closed unexpectedly last time. */
    val lastCrash: StateFlow<String?> = _lastCrash.asStateFlow()
    fun dismissCrash() {
        runCatching { crashFile.delete() }
        _lastCrash.value = null
    }

    fun refreshGroups() {
        if (tdlibManager.authState.value is TdlibAuthState.Authenticated) {
            viewModelScope.launch { mediaSource.loadChats() }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSelectedMediaType(type: MediaType) {
        _selectedMediaType.value = type
    }

    fun setSizeFilter(filter: SizeFilter) {
        _sizeFilter.value = filter
    }

    fun setSortMode(mode: SortMode) {
        _sortMode.value = mode
    }

    fun toggleGridView() {
        _isGridView.value = !_isGridView.value
    }

    fun toggleItemSelection(itemId: String) {
        val current = _selectedItemIds.value.toMutableSet()
        if (current.contains(itemId)) {
            current.remove(itemId)
        } else {
            current.add(itemId)
        }
        _selectedItemIds.value = current
    }

    fun selectAll() {
        val allIds = currentGroupMedia.value.map { it.id }.toSet()
        _selectedItemIds.value = allIds
        showToast("Selected all ${allIds.size} files")
    }

    fun deselectAll() {
        _selectedItemIds.value = emptySet()
        showToast("Cleared selection")
    }

    fun invertSelection() {
        val current = _selectedItemIds.value
        val allIds = currentGroupMedia.value.map { it.id }.toSet()
        _selectedItemIds.value = allIds - current
    }

    fun selectAllOfType(type: MediaType) {
        val matchingIds = currentGroupMedia.value.filter { it.mediaType == type }.map { it.id }.toSet()
        val current = _selectedItemIds.value.toMutableSet()
        current.addAll(matchingIds)
        _selectedItemIds.value = current
        showToast("Selected all ${type.label} (${matchingIds.size})")
    }

    fun downloadSelectedItems() {
        val selectedIds = _selectedItemIds.value
        if (selectedIds.isEmpty()) {
            showToast("Please select items to download first")
            return
        }
        val itemsToDownload = currentGroupMedia.value.filter { it.id in selectedIds }
        downloadManager.enqueueDownloads(itemsToDownload)
        _selectedItemIds.value = emptySet()
        showToast("Queued ${itemsToDownload.size} files for download")
    }

    fun downloadSingleItem(item: TelegramMediaItem) {
        downloadManager.enqueueDownloads(listOf(item))
        showToast("Queued '${item.fileName}' for download")
    }

    fun setPreviewItem(item: TelegramMediaItem?) {
        _previewItem.value = item
    }

    // Phone sign-in (real Telegram login through TDLib)
    fun sendTdlibPhoneNumber(phoneNumber: String) {
        val error = AuthInput.phoneError(phoneNumber)
        if (error != null) {
            showToast(error)
            return
        }
        tdlibManager.submitPhone(phoneNumber)
    }

    fun verifyTdlibCode(code: String) {
        val error = AuthInput.codeError(code)
        if (error != null) {
            showToast(error)
            return
        }
        tdlibManager.submitCode(code)
    }

    fun verifyTdlibPassword(password: String) {
        val error = AuthInput.passwordError(password)
        if (error != null) {
            showToast(error)
            return
        }
        tdlibManager.submitPassword(password)
    }

    fun resendTdlibCode() = tdlibManager.resendCode()

    fun clearTdlibError() = tdlibManager.clearError()

    // Bot API Auth methods
    fun loginBotToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.isBlank()) {
            showToast("Please enter a Telegram Bot Token")
            return
        }
        viewModelScope.launch {
            showToast("Validating bot token with Telegram...")
            val result = repository.loginWithBotTokenRemote(trimmed)
            if (result.isSuccess) {
                _currentScreen.value = AppScreen.GROUPS
                showToast("Connected: @${result.getOrNull()?.username ?: "bot"}")
            } else {
                showToast("Bot Error: ${result.exceptionOrNull()?.message ?: "Invalid Token"}")
            }
        }
    }

    fun addPublicChannel(handle: String) {
        if (tdlibManager.authState.value !is TdlibAuthState.Authenticated) {
            showToast("Sign in with your Telegram phone number first to look up public channels.")
            return
        }
        viewModelScope.launch {
            showToast("Looking up ${handle.trim()}...")
            val result = mediaSource.resolvePublic(handle)
            val group = result.getOrNull()
            if (group != null) {
                openGroup(group)
            } else {
                showToast(result.exceptionOrNull()?.message ?: "Couldn't find that channel.")
            }
        }
    }

    fun logout() {
        // End the Telegram session too, so the next launch asks for the phone number again.
        if (tdlibManager.authState.value is TdlibAuthState.Authenticated) {
            tdlibManager.logOut()
        }
        repository.logout()
        mediaSource.reset()
        _selectedGroup.value = null
        _selectedItemIds.value = emptySet()
        screenStack.clear()
        _currentScreen.value = AppScreen.AUTH
        showToast("Logged out from Telegram")
    }

    // Download controls
    fun pauseTask(taskId: String) = downloadManager.pauseTask(taskId)
    fun resumeTask(taskId: String) = downloadManager.resumeTask(taskId)
    fun cancelTask(taskId: String) = downloadManager.cancelTask(taskId)
    fun pauseAll() = downloadManager.pauseAll()
    fun resumeAll() = downloadManager.resumeAll()
    fun clearCompleted() = downloadManager.clearCompleted()
    fun deleteDownloadedFile(id: String) = downloadManager.deleteDownloadedFile(id)

    fun showToast(message: String) {
        _toastMessage.value = message
    }

    fun clearToast() {
        _toastMessage.value = null
    }
}
