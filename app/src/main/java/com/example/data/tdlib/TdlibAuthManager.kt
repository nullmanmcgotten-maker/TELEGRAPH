package com.example.data.tdlib

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.BuildConfig
import com.example.model.SessionType
import com.example.model.TelegramUser
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Where phone sign-in currently is. WaitingCode / WaitingPassword carry a [nonce] so a fresh
 * prompt from Telegram is always a new value, even if every other field is the same as before.
 */
sealed class TdlibAuthState {
    /** TDLib hasn't been started yet. */
    object Uninitialized : TdlibAuthState()

    /** TDLib is starting or applying its parameters. */
    object Starting : TdlibAuthState()

    /** This build has no Telegram api_id / api_hash, so phone sign-in can't work. */
    object NotConfigured : TdlibAuthState()

    object WaitingPhoneNumber : TdlibAuthState()

    data class WaitingCode(
        val phoneNumber: String,
        val hint: String,
        val canResend: Boolean,
        val timeoutSeconds: Int,
        val nonce: Long
    ) : TdlibAuthState()

    data class WaitingPassword(val passwordHint: String, val nonce: Long) : TdlibAuthState()

    /** Telegram asked for a step this app can't perform (for example, creating a new account). */
    data class Unsupported(val message: String) : TdlibAuthState()

    data class Authenticated(val user: TelegramUser) : TdlibAuthState()
}

/**
 * Real Telegram phone sign-in on TDLib's Java API (org.drinkless.tdlib.Client / TdApi).
 *
 * api_id / api_hash come from the build (BuildConfig, filled from the TELEGRAM_API_ID and
 * TELEGRAM_API_HASH secrets). TDLib keeps its session in the app's no-backup directory, so it
 * is not copied into cloud backups; the session survives app restarts until you log out.
 */
class TdRequestException(val code: Int, override val message: String) : Exception(message)

class TdlibAuthManager(
    context: Context,
    private val apiId: Int = BuildConfig.TELEGRAM_API_ID.toIntOrNull() ?: 0,
    private val apiHash: String = BuildConfig.TELEGRAM_API_HASH
) {

    val isConfigured: Boolean = apiId > 0 && apiHash.length == 32

    private val appContext = context.applicationContext
    private val lock = Any()
    private var client: Client? = null
    private var pendingPhone: String? = null
    private val nonce = AtomicLong(0)

    private val _authState = MutableStateFlow<TdlibAuthState>(
        if (isConfigured) TdlibAuthState.Uninitialized else TdlibAuthState.NotConfigured
    )
    val authState: StateFlow<TdlibAuthState> = _authState.asStateFlow()

    private val _busy = MutableStateFlow(false)
    /** True from submitting a step until Telegram answers (new state or an error). */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _fileUpdates = MutableSharedFlow<TdApi.File>(extraBufferCapacity = 256)
    /** Every TDLib file update (download progress/completion). */
    val fileUpdates: SharedFlow<TdApi.File> = _fileUpdates.asSharedFlow()

    /** Sends any TDLib request and suspends for the answer; throws [TdRequestException] on a TDLib error. */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T : TdApi.Object> call(function: TdApi.Function<T>): T =
        suspendCancellableCoroutine { cont ->
            val current = synchronized(lock) { client }
            if (current == null) {
                cont.resumeWithException(TdRequestException(0, "Telegram isn't running yet."))
                return@suspendCancellableCoroutine
            }
            current.send(function, { result ->
                if (result is TdApi.Error) {
                    cont.resumeWithException(TdRequestException(result.code, result.message))
                } else if (cont.isActive) {
                    cont.resume(result as T)
                }
            }, { e -> if (cont.isActive) cont.resumeWithException(e) })
        }

    fun clearError() {
        _error.value = null
    }

    /** Starts TDLib if it isn't running. Safe to call repeatedly. */
    fun start() {
        if (!isConfigured) return
        synchronized(lock) {
            if (client != null) return
            _authState.value = TdlibAuthState.Starting
            try {
                System.loadLibrary("tdjni")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "libtdjni.so could not be loaded", e)
                _authState.value = TdlibAuthState.Unsupported(
                    "This device isn't supported: the Telegram library has no build for its processor."
                )
                return
            }
            try {
                Client.execute(TdApi.SetLogVerbosityLevel(1)) // TDLib's default logging is very verbose
            } catch (_: Throwable) {
                // Log level is a nicety; never block sign-in on it.
            }
            client = Client.create(
                Client.ResultHandler { update -> onUpdate(update) },
                Client.ExceptionHandler { e -> reportException(e) },
                Client.ExceptionHandler { e -> reportException(e) }
            )
        }
    }

    /** Sends the phone number now if TDLib is ready for it, otherwise as soon as it is. */
    fun submitPhone(phone: String) {
        _error.value = null
        _busy.value = true
        pendingPhone = AuthInput.normalizePhone(phone)
        start()
        when (_authState.value) {
            is TdlibAuthState.WaitingPhoneNumber,
            is TdlibAuthState.WaitingCode,
            is TdlibAuthState.WaitingPassword -> sendPendingPhone()
            else -> Unit
        }
    }

    fun submitCode(code: String) {
        _error.value = null
        _busy.value = true
        send(TdApi.CheckAuthenticationCode(code.trim()))
    }

    fun submitPassword(password: String) {
        _error.value = null
        _busy.value = true
        send(TdApi.CheckAuthenticationPassword(password))
    }

    fun resendCode() {
        _error.value = null
        _busy.value = true
        send(TdApi.ResendAuthenticationCode())
    }

    /** Ends the session on Telegram's side and deletes TDLib's local data, then restarts at the phone step. */
    fun logOut() {
        pendingPhone = null
        _busy.value = false
        _error.value = null
        send(TdApi.LogOut())
    }

    private fun send(function: TdApi.Function<*>) {
        val current = synchronized(lock) { client }
        if (current == null) {
            _busy.value = false
            _error.value = "Telegram isn't running yet. Try again in a moment."
            return
        }
        current.send(function) { result -> handleResult(result) }
    }

    private fun sendPendingPhone() {
        val phone = pendingPhone ?: return
        pendingPhone = null
        send(TdApi.SetAuthenticationPhoneNumber(phone, null))
    }

    private fun handleResult(result: TdApi.Object?) {
        if (result is TdApi.Error) {
            _busy.value = false
            _error.value = TdErrors.friendly(result.message)
        }
    }

    private fun reportException(e: Throwable) {
        Log.e(TAG, "TDLib exception", e)
        _busy.value = false
        _error.value = "Telegram library error: ${e.message ?: e.javaClass.simpleName}"
    }

    private fun onUpdate(update: TdApi.Object?) {
        if (update is TdApi.UpdateAuthorizationState) {
            onAuthorizationState(update.authorizationState)
        } else if (update is TdApi.UpdateFile) {
            _fileUpdates.tryEmit(update.file)
        }
    }

    private fun onAuthorizationState(state: TdApi.AuthorizationState?) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> sendParameters()

            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                _busy.value = pendingPhone != null
                _authState.value = TdlibAuthState.WaitingPhoneNumber
                sendPendingPhone()
            }

            is TdApi.AuthorizationStateWaitCode -> {
                val info = state.codeInfo
                _busy.value = false
                _authState.value = TdlibAuthState.WaitingCode(
                    phoneNumber = info?.phoneNumber.orEmpty(),
                    hint = TdErrors.codeHint(info?.type?.javaClass?.simpleName.orEmpty()),
                    canResend = info?.nextType != null,
                    timeoutSeconds = info?.timeout ?: 0,
                    nonce = nonce.incrementAndGet()
                )
            }

            is TdApi.AuthorizationStateWaitPassword -> {
                _busy.value = false
                _authState.value = TdlibAuthState.WaitingPassword(
                    passwordHint = state.passwordHint.orEmpty(),
                    nonce = nonce.incrementAndGet()
                )
            }

            is TdApi.AuthorizationStateReady -> loadProfile()

            is TdApi.AuthorizationStateWaitRegistration -> {
                _busy.value = false
                _authState.value = TdlibAuthState.Unsupported(
                    "This number has no Telegram account yet. Create one in the official Telegram app first, then sign in here."
                )
            }

            is TdApi.AuthorizationStateLoggingOut,
            is TdApi.AuthorizationStateClosing -> Unit

            is TdApi.AuthorizationStateClosed -> {
                // After log out TDLib closes itself; start a fresh client so a new login works.
                synchronized(lock) { client = null }
                _busy.value = false
                _authState.value = TdlibAuthState.Uninitialized
                start()
            }

            else -> {
                _busy.value = false
                _authState.value = TdlibAuthState.Unsupported(
                    "Telegram asked for a step this app doesn't support yet (${state?.javaClass?.simpleName ?: "unknown"})."
                )
            }
        }
    }

    private fun sendParameters() {
        val base = File(appContext.noBackupFilesDir, "tdlib")
        val request = TdApi.SetTdlibParameters()
        request.databaseDirectory = File(base, "db").apply { mkdirs() }.absolutePath
        request.filesDirectory = File(base, "files").apply { mkdirs() }.absolutePath
        request.databaseEncryptionKey = ByteArray(0)
        request.useFileDatabase = true
        request.useChatInfoDatabase = true
        request.useMessageDatabase = false
        request.useSecretChats = false
        request.apiId = apiId
        request.apiHash = apiHash
        request.systemLanguageCode = Locale.getDefault().toLanguageTag()
        request.deviceModel = Build.MODEL ?: "Android"
        request.systemVersion = Build.VERSION.RELEASE ?: ""
        request.applicationVersion = BuildConfig.VERSION_NAME
        send(request)
    }

    private fun loadProfile() {
        val current = synchronized(lock) { client } ?: return
        current.send(TdApi.GetMe()) { result ->
            _busy.value = false
            val user = result as? TdApi.User
            if (result is TdApi.Error) {
                _error.value = TdErrors.friendly(result.message)
            }
            val username = user?.usernames?.activeUsernames?.firstOrNull().orEmpty()
            val phone = user?.phoneNumber.orEmpty()
            _authState.value = TdlibAuthState.Authenticated(
                TelegramUser(
                    id = user?.id ?: 0L,
                    firstName = user?.firstName.orEmpty().ifBlank { "Telegram User" },
                    lastName = user?.lastName.orEmpty(),
                    username = username,
                    phone = if (phone.isNotEmpty()) "+$phone" else "",
                    avatarUrl = "",
                    sessionType = SessionType.PHONE_SESSION
                )
            )
        }
    }

    private companion object {
        const val TAG = "TdlibAuthManager"
    }
}
