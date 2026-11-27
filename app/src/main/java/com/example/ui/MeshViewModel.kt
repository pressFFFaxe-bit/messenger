package com.example.ui

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.MeshChatApplication
import com.example.data.LocalSessionSnapshot
import com.example.data.LoginRequest
import com.example.data.MeshMessage
import com.example.data.PeerStatusEntry
import com.example.data.PublicUser
import com.example.data.PushRequest
import com.example.data.RegisterRequest
import com.example.data.RoomJoinRequest
import com.example.network.ServerRuntimeState
import com.example.network.TsnetUiState
import com.example.service.MeshForegroundService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
sealed interface MeshRoute {
    @Serializable
    data object Tailscale : MeshRoute

    @Serializable
    data object Auth : MeshRoute

    @Serializable
    data object Lobby : MeshRoute

    @Serializable
    data object Chat : MeshRoute
}

data class MeshUiState(
    val initialized: Boolean = false,
    val tsnet: TsnetUiState = TsnetUiState(),
    val server: ServerRuntimeState = ServerRuntimeState(),
    val foregroundServiceRunning: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val token: String? = null,
    val currentUser: PublicUser? = null,
    val roomKey: String? = null,
    val peers: List<PeerStatusEntry> = emptyList(),
    val messages: List<MeshMessage> = emptyList(),
    val pendingImage: PreparedImageAttachment? = null,
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val toastMessage: String? = null,
    val defaultDeviceName: String = Build.MODEL.takeIf { !it.isNullOrBlank() } ?: "Android",
)

private data class SessionMutableState(
    val initialized: Boolean = false,
    val token: String? = null,
    val currentUser: PublicUser? = null,
    val pendingImage: PreparedImageAttachment? = null,
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val toastMessage: String? = null,
)

class MeshViewModel(application: Application) : AndroidViewModel(application) {
    private val container = (application as MeshChatApplication).container
    private val repository = container.repository
    private val tsnetManager = container.tsnetManager
    private val syncEngine = container.syncEngine
    private val ktorServer = container.ktorServer

    private val sessionState = MutableStateFlow(SessionMutableState())
    private val _hostnameInput = MutableStateFlow("meshchat-android")
    val hostnameInput: StateFlow<String> = _hostnameInput.asStateFlow()

    val uiState: StateFlow<MeshUiState> = combine(
        sessionState,
        tsnetManager.state,
        ktorServer.state,
        combine(
            repository.dbFlow,
            repository.peerOnlineFlow,
            MeshForegroundService.isRunning,
            MeshForegroundService.wakeLockHeld,
        ) { db, onlineMap, fgRunning, wakeLock ->
            Quad(db, onlineMap, fgRunning, wakeLock)
        },
    ) { session, tsnet, server, quad ->
        val (db, onlineMap, fgRunning, wakeLock) = quad
        val activeUser = session.currentUser?.let { cur ->
            db.users.firstOrNull { it.deviceKey == cur.deviceKey }?.toPublicUser() ?: cur
        }
        val peerEntries = db.room.peers.map { peer ->
            val isSelf = activeUser != null && peer.deviceKey == activeUser.deviceKey
            PeerStatusEntry(
                deviceKey = peer.deviceKey,
                deviceName = peer.deviceName,
                endpoint = peer.endpoint,
                lastSeen = peer.lastSeen,
                isSelf = isSelf,
                online = if (isSelf) true else (onlineMap[peer.deviceKey] == true),
            )
        }
        MeshUiState(
            initialized = session.initialized,
            tsnet = tsnet,
            server = server,
            foregroundServiceRunning = fgRunning,
            wakeLockHeld = wakeLock,
            token = session.token,
            currentUser = activeUser,
            roomKey = db.room.roomKey,
            peers = peerEntries,
            messages = db.messages,
            pendingImage = session.pendingImage,
            isBusy = session.isBusy,
            errorMessage = session.errorMessage,
            toastMessage = session.toastMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = MeshUiState(),
    )

    init {
        viewModelScope.launch {
            // Start Ktor CIO server immediately so port 8000 is live even before foreground promotion
            ktorServer.start(port = 8000)
            syncEngine.startBackgroundLoops()

            val snapshot = repository.loadSessionSnapshot()
            _hostnameInput.value = snapshot.hostname.ifBlank { "meshchat-android" }

            val restoredUser = repository.authenticateToken(snapshot.token)
            sessionState.update {
                it.copy(
                    initialized = true,
                    token = if (restoredUser != null) snapshot.token else null,
                    currentUser = restoredUser?.toPublicUser(),
                )
            }
        }

        // Automatically keep local user endpoint synced when tsnet assigns 100.x.y.z
        viewModelScope.launch {
            tsnetManager.state.collect { ts ->
                val ip = ts.tailscaleIp
                val user = sessionState.value.currentUser
                if (!ip.isNullOrBlank() && user != null) {
                    val expected = "$ip:8000"
                    if (user.endpoint != expected) {
                        repository.updateCurrentUserEndpoint(user.deviceKey, expected)
                    }
                }
            }
        }
    }

    fun startForegroundNodeService() {
        MeshForegroundService.start(getApplication())
    }

    fun stopForegroundNodeService() {
        MeshForegroundService.stop(getApplication())
    }

    fun updateHostname(name: String) {
        _hostnameInput.value = name
    }

    fun connectTailscaleInteractive(hostname: String) {
        viewModelScope.launch {
            clearMessages()
            val cleanHost = hostname.trim().ifEmpty { "meshchat-android" }
            _hostnameInput.value = cleanHost
            persistSession(sessionState.value.token, cleanHost)
            startForegroundNodeService()
            tsnetManager.startNode(hostname = cleanHost, authKey = "", localPort = 8000)
        }
    }

    fun connectTailscaleWithAuthKey(hostname: String, authKey: String) {
        val trimmedKey = authKey.trim()
        if (trimmedKey.isEmpty()) {
            setError("Введите Auth Key (формат tskey-auth-...)")
            return
        }
        viewModelScope.launch {
            clearMessages()
            val cleanHost = hostname.trim().ifEmpty { "meshchat-android" }
            _hostnameInput.value = cleanHost
            persistSession(sessionState.value.token, cleanHost)
            startForegroundNodeService()
            tsnetManager.startNode(hostname = cleanHost, authKey = trimmedKey, localPort = 8000)
        }
    }

    fun enableLocalLanFallback() {
        startForegroundNodeService()
        tsnetManager.enableLocalFallback()
    }

    fun logoutTailscale() {
        viewModelScope.launch {
            tsnetManager.logout()
            showToast("Узел Tailscale отключён")
        }
    }

    fun registerNode(
        login: String,
        password: String,
        deviceName: String,
        endpoint: String,
        onSuccess: (hasRoom: Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            setBusy(true)
            clearMessages()
            try {
                val res = repository.registerUser(
                    RegisterRequest(
                        login = login,
                        password = password,
                        deviceName = deviceName,
                        endpoint = endpoint,
                    )
                )
                persistSession(res.token, _hostnameInput.value)
                sessionState.update {
                    it.copy(token = res.token, currentUser = res.user, isBusy = false)
                }
                val hasRoom = !repository.readDb().room.roomKey.isNullOrBlank()
                onSuccess(hasRoom)
            } catch (e: Exception) {
                sessionState.update { it.copy(isBusy = false, errorMessage = e.message ?: "Ошибка регистрации") }
            }
        }
    }

    fun loginNode(
        login: String,
        password: String,
        endpointOverride: String?,
        onSuccess: (hasRoom: Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            setBusy(true)
            clearMessages()
            try {
                val res = repository.loginUser(
                    LoginRequest(
                        login = login,
                        password = password,
                        endpoint = endpointOverride?.takeIf { it.isNotBlank() },
                    )
                )
                persistSession(res.token, _hostnameInput.value)
                sessionState.update {
                    it.copy(token = res.token, currentUser = res.user, isBusy = false)
                }
                onSuccess(!res.room.roomKey.isNullOrBlank())
            } catch (e: Exception) {
                sessionState.update { it.copy(isBusy = false, errorMessage = e.message ?: "Ошибка входа") }
            }
        }
    }

    fun createRoom(onCreated: () -> Unit) {
        viewModelScope.launch {
            val user = repository.authenticateToken(sessionState.value.token)
            if (user == null) {
                setError("Сессия узла не найдена, выполните вход")
                return@launch
            }
            setBusy(true)
            clearMessages()
            try {
                val res = repository.createRoom(user)
                sessionState.update { it.copy(isBusy = false, toastMessage = "Создана комната ${res.roomKey}") }
                onCreated()
            } catch (e: Exception) {
                sessionState.update { it.copy(isBusy = false, errorMessage = e.message ?: "Ошибка создания комнаты") }
            }
        }
    }

    fun joinRoom(roomKey: String, peerEndpoint: String, onJoined: () -> Unit) {
        viewModelScope.launch {
            val user = repository.authenticateToken(sessionState.value.token)
            if (user == null) {
                setError("Сессия узла не найдена, выполните вход")
                return@launch
            }
            setBusy(true)
            clearMessages()
            try {
                val res = syncEngine.joinRoom(
                    RoomJoinRequest(roomKey = roomKey, peerEndpoint = peerEndpoint),
                    user,
                )
                sessionState.update {
                    it.copy(isBusy = false, toastMessage = "Подключено к ${res.roomKey}")
                }
                onJoined()
            } catch (e: Exception) {
                sessionState.update {
                    it.copy(isBusy = false, errorMessage = e.message ?: "Не удалось подключиться к комнате")
                }
            }
        }
    }

    fun attachImage(uri: Uri) {
        viewModelScope.launch {
            val prepared = ImageCompressor.prepareFromUri(getApplication(), uri)
            if (prepared != null) {
                sessionState.update { it.copy(pendingImage = prepared) }
            } else {
                showToast("Не удалось обработать изображение")
            }
        }
    }

    fun clearPendingImage() {
        sessionState.update { it.copy(pendingImage = null) }
    }

    fun sendMessage(text: String) {
        val cleanText = text.trim()
        val attachment = sessionState.value.pendingImage
        if (cleanText.isEmpty() && attachment == null) return

        viewModelScope.launch {
            val user = repository.authenticateToken(sessionState.value.token) ?: return@launch
            try {
                if (attachment != null) {
                    val (origName, thumbName) = repository.storeUploadedImageBytes(
                        originalFilename = attachment.displayName,
                        originalBytes = attachment.originalBytes,
                        thumbFilename = "thumb.jpg",
                        thumbBytes = attachment.thumbBytes,
                    )
                    syncEngine.createAndBroadcastMessage(
                        user = user,
                        msgType = "image",
                        content = cleanText,
                        thumbFile = thumbName,
                        originalFile = origName,
                        thumbBytes = attachment.thumbBytes,
                    )
                    sessionState.update { it.copy(pendingImage = null) }
                } else {
                    syncEngine.createAndBroadcastMessage(
                        user = user,
                        msgType = "text",
                        content = cleanText,
                    )
                }
            } catch (e: Exception) {
                showToast(e.message ?: "Ошибка отправки")
            }
        }
    }

    fun clearChat() {
        viewModelScope.launch {
            val user = repository.authenticateToken(sessionState.value.token) ?: return@launch
            val removed = repository.clearChat()
            if (removed.isNotEmpty()) {
                syncEngine.launchPushToPeers(
                    PushRequest(action = "clear", tombstones = removed),
                    excludeDeviceKey = user.deviceKey,
                )
            }
            showToast("Чат очищен (разослано tombstones: ${removed.size})")
        }
    }

    fun triggerManualSync() {
        syncEngine.launchSyncOnce()
        showToast("Запущена P2P синхронизация (gossip + manifest)")
    }

    fun resolveThumbFile(thumbFile: String?): File? {
        if (thumbFile.isNullOrBlank()) return null
        return repository.getThumbFile(thumbFile)
    }

    fun downloadOriginal(message: MeshMessage, onResult: (File?) -> Unit) {
        val orig = message.originalFile ?: return onResult(null)
        viewModelScope.launch {
            showToast("Загрузка оригинала через tsnet...")
            val file = syncEngine.downloadOriginalImage(message.senderEndpoint, orig)
            if (file != null) {
                showToast("Оригинал сохранён: ${file.name}")
            } else {
                showToast("Пир недоступен или оригинал удалён (>48ч)")
            }
            onResult(file)
        }
    }

    fun logoutNode(onLoggedOut: () -> Unit) {
        viewModelScope.launch {
            persistSession(null, _hostnameInput.value)
            sessionState.update {
                it.copy(token = null, currentUser = null, pendingImage = null, errorMessage = null)
            }
            onLoggedOut()
        }
    }

    fun clearError() {
        sessionState.update { it.copy(errorMessage = null) }
    }

    fun consumeToast() {
        sessionState.update { it.copy(toastMessage = null) }
    }

    fun showToast(message: String) {
        sessionState.update { it.copy(toastMessage = message) }
    }

    private fun setError(message: String) {
        sessionState.update { it.copy(errorMessage = message) }
    }

    private fun clearMessages() {
        sessionState.update { it.copy(errorMessage = null) }
    }

    private fun setBusy(busy: Boolean) {
        sessionState.update { it.copy(isBusy = busy) }
    }

    private suspend fun persistSession(token: String?, hostname: String) {
        repository.saveSessionSnapshot(LocalSessionSnapshot(token = token, hostname = hostname))
    }
}

private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)
