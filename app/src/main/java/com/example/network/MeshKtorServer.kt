package com.example.network

import com.example.data.AuthMeResponse
import com.example.data.ClearChatResponse
import com.example.data.ErrorResponse
import com.example.data.GossipRequest
import com.example.data.LoginRequest
import com.example.data.ManifestItem
import com.example.data.MeshApiException
import com.example.data.MeshRepository
import com.example.data.MessagesResponse
import com.example.data.PushRequest
import com.example.data.PushResponse
import com.example.data.RegisterRequest
import com.example.data.RoomJoinRequest
import com.example.data.SendMessageResponse
import com.example.data.SendTextRequest
import com.example.data.SyncManifestResponse
import com.example.data.UserRecord
import com.example.data.WsEventPayload
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readRemaining
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.io.readByteArray
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds

data class ServerRuntimeState(
    val running: Boolean = false,
    val port: Int = 8000,
    val error: String? = null,
)

/**
 * Embedded Ktor CIO HTTP + WebSocket server running on port 8000.
 * Serves both localhost/LAN requests AND virtual tsnet :8000 ingress forwarded by tsnet-bridge.
 * 1-to-1 endpoint and JSON/WebSocket compatibility with bridge.py.
 */
class MeshKtorServer(
    private val repository: MeshRepository,
    private val tsnetManager: TsnetNodeManager,
    private val syncEngine: MeshSyncEngine,
    private val wsHub: WebSocketHub,
    private val json: Json,
) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    private val _state = MutableStateFlow(ServerRuntimeState())
    val state: StateFlow<ServerRuntimeState> = _state.asStateFlow()

    @Synchronized
    fun start(port: Int = 8000) {
        if (server != null && _state.value.running) return
        stop()

        try {
            val instance = embeddedServer(CIO, host = "0.0.0.0", port = port) {
                install(ContentNegotiation) {
                    json(json)
                }
                install(WebSockets) {
                    pingPeriod = 25.seconds
                    timeout = 60.seconds
                    maxFrameSize = 10L * 1024L * 1024L
                }

                routing {
                    get("/health") {
                        call.respondText("ok", ContentType.Text.Plain)
                    }

                    // ── System & Auth ──
                    get("/api/system/tailscale-ip") {
                        call.respond(tsnetManager.refreshDetectedIps())
                    }

                    post("/api/auth/register") {
                        handleApi(call) {
                            val req = call.receive<RegisterRequest>()
                            call.respond(repository.registerUser(req))
                        }
                    }

                    post("/api/auth/login") {
                        handleApi(call) {
                            val req = call.receive<LoginRequest>()
                            call.respond(repository.loginUser(req))
                        }
                    }

                    get("/api/auth/me") {
                        handleApi(call) {
                            val user = requireUser(call)
                            val db = repository.readDb()
                            call.respond(
                                AuthMeResponse(
                                    login = user.login,
                                    deviceName = user.deviceName,
                                    deviceKey = user.deviceKey,
                                    endpoint = user.endpoint,
                                    roomKey = db.room.roomKey,
                                )
                            )
                        }
                    }

                    // ── Room Management ──
                    post("/api/room/create") {
                        handleApi(call) {
                            val user = requireUser(call)
                            call.respond(repository.createRoom(user))
                        }
                    }

                    post("/api/room/join") {
                        handleApi(call) {
                            val user = requireUser(call)
                            val req = call.receive<RoomJoinRequest>()
                            call.respond(syncEngine.joinRoom(req, user))
                        }
                    }

                    get("/api/room/status") {
                        handleApi(call) {
                            val user = requireUser(call)
                            call.respond(repository.getRoomStatus(user))
                        }
                    }

                    // ── P2P Gossip, Push & Anti-Entropy Sync ──
                    post("/api/gossip") {
                        handleApi(call) {
                            val req = call.receive<GossipRequest>()
                            call.respond(repository.handleIncomingGossip(req))
                        }
                    }

                    post("/api/push") {
                        handleApi(call) {
                            val req = call.receive<PushRequest>()
                            val db = repository.readDb()
                            val localRoomKey = db.room.roomKey
                            if (!localRoomKey.isNullOrBlank() &&
                                !req.roomKey.isNullOrBlank() &&
                                req.roomKey != localRoomKey
                            ) {
                                throw MeshApiException(403, "Room key mismatch")
                            }

                            if (req.tombstones.isNotEmpty()) {
                                val added = repository.applyTombstones(req.tombstones)
                                call.respond(PushResponse(status = "ok", tombstonesAdded = added.size))
                                return@handleApi
                            }

                            if (req.message != null) {
                                val peerEps = repository.getOtherPeers(db).map { it.endpoint }
                                val (inserted, saved) = repository.saveIncomingMessage(
                                    msg = req.message,
                                    thumbB64 = req.thumbB64,
                                )
                                if (inserted && saved != null && saved.type == "image" && !saved.thumbFile.isNullOrBlank()) {
                                    if (repository.getThumbFile(saved.thumbFile) == null) {
                                        serverScope.launch {
                                            syncEngine.downloadThumbIfMissing(
                                                saved.thumbFile,
                                                listOf(saved.senderEndpoint) + peerEps,
                                            )
                                        }
                                    }
                                }
                                call.respond(PushResponse(status = "ok", inserted = inserted))
                                return@handleApi
                            }

                            call.respond(PushResponse(status = "ignored"))
                        }
                    }

                    get("/api/sync/manifest") {
                        handleApi(call) {
                            val requestedRoom = call.request.queryParameters["room_key"]
                            val db = repository.readDb()
                            val localRoomKey = db.room.roomKey
                            if (!requestedRoom.isNullOrBlank() &&
                                !localRoomKey.isNullOrBlank() &&
                                requestedRoom != localRoomKey
                            ) {
                                throw MeshApiException(403, "Room key mismatch")
                            }
                            val items = db.messages.map {
                                ManifestItem(
                                    uuid = it.uuid,
                                    timestampUtc = it.timestampUtc,
                                    type = it.type,
                                    thumbFile = it.thumbFile,
                                )
                            }
                            call.respond(
                                SyncManifestResponse(
                                    roomKey = localRoomKey,
                                    messages = items,
                                    tombstones = db.tombstones,
                                )
                            )
                        }
                    }

                    get("/api/sync/message/{msg_uuid}") {
                        handleApi(call) {
                            val msgUuid = call.parameters["msg_uuid"].orEmpty()
                            val db = repository.readDb()
                            if (msgUuid in db.tombstones) {
                                throw MeshApiException(404, "Message deleted")
                            }
                            val found = db.messages.firstOrNull { it.uuid == msgUuid }
                                ?: throw MeshApiException(404, "Message not found")
                            call.respond(found)
                        }
                    }

                    // ── Messaging & Media ──
                    get("/api/messages") {
                        handleApi(call) {
                            requireUser(call)
                            val db = repository.readDb()
                            call.respond(MessagesResponse(messages = db.messages))
                        }
                    }

                    post("/api/send/text") {
                        handleApi(call) {
                            val user = requireUser(call)
                            val req = call.receive<SendTextRequest>()
                            val text = req.content.trim()
                            if (text.isEmpty()) {
                                throw MeshApiException(400, "Message content cannot be empty")
                            }
                            val msg = syncEngine.createAndBroadcastMessage(
                                user = user,
                                msgType = "text",
                                content = text,
                            )
                            call.respond(SendMessageResponse(status = "ok", message = msg))
                        }
                    }

                    post("/api/send/image") {
                        handleApi(call) {
                            val user = requireUser(call)
                            val multipart = call.receiveMultipart()
                            var originalBytes: ByteArray? = null
                            var originalFilename: String? = null
                            var thumbBytes: ByteArray? = null
                            var thumbFilename: String? = null
                            var caption = ""

                            multipart.forEachPart { part ->
                                when (part) {
                                    is PartData.FormItem -> {
                                        if (part.name == "content") {
                                            caption = part.value
                                        }
                                    }

                                    is PartData.FileItem -> {
                                        val bytes = part.provider().readRemaining().readByteArray()
                                        when (part.name) {
                                            "original" -> {
                                                originalBytes = bytes
                                                originalFilename = part.originalFileName
                                            }

                                            "thumb" -> {
                                                thumbBytes = bytes
                                                thumbFilename = part.originalFileName
                                            }
                                        }
                                    }

                                    else -> Unit
                                }
                                part.dispose()
                            }

                            val orig = originalBytes
                                ?: throw MeshApiException(400, "Missing original image part")
                            val (origName, thumbName) = repository.storeUploadedImageBytes(
                                originalFilename = originalFilename,
                                originalBytes = orig,
                                thumbFilename = thumbFilename,
                                thumbBytes = thumbBytes,
                            )
                            val msg = syncEngine.createAndBroadcastMessage(
                                user = user,
                                msgType = "image",
                                content = caption.trim(),
                                thumbFile = thumbName,
                                originalFile = origName,
                                thumbBytes = thumbBytes ?: orig,
                            )
                            call.respond(SendMessageResponse(status = "ok", message = msg))
                        }
                    }

                    post("/api/chat/clear") {
                        handleApi(call) {
                            val user = requireUser(call)
                            val removed = repository.clearChat()
                            if (removed.isNotEmpty()) {
                                syncEngine.launchPushToPeers(
                                    PushRequest(action = "clear", tombstones = removed),
                                    excludeDeviceKey = user.deviceKey,
                                )
                            }
                            call.respond(ClearChatResponse(status = "ok", clearedCount = removed.size))
                        }
                    }

                    // ── Static Media & Original Downloads (Path-Traversal Hardened) ──
                    get("/uploads/thumbs/{filename}") {
                        val name = call.parameters["filename"].orEmpty()
                        val file = repository.getThumbFile(name)
                        if (file == null) {
                            call.respond(HttpStatusCode.NotFound, ErrorResponse("Thumbnail not found"))
                        } else {
                            call.respondFile(file)
                        }
                    }

                    get("/uploads/originals/{filename}") {
                        val name = call.parameters["filename"].orEmpty()
                        val file = repository.getOriginalFile(name)
                        if (file == null) {
                            call.respond(HttpStatusCode.NotFound, ErrorResponse("Original file not found"))
                        } else {
                            call.respondFile(file)
                        }
                    }

                    get("/api/original/{filename}") {
                        val name = call.parameters["filename"].orEmpty()
                        val file = repository.getOriginalFile(name)
                        if (file == null) {
                            call.respond(HttpStatusCode.NotFound, ErrorResponse("Original file not found"))
                        } else {
                            call.response.header(
                                HttpHeaders.ContentDisposition,
                                ContentDisposition.Attachment.withParameter(
                                    ContentDisposition.Parameters.FileName,
                                    file.name,
                                ).toString(),
                            )
                            call.respondFile(file)
                        }
                    }

                    // ── Real-Time WebSocket (/ws) ──
                    webSocket("/ws") {
                        wsHub.connect(this)
                        try {
                            val db = repository.readDb()
                            val connectedPayload = WsEventPayload(
                                event = "connected",
                                roomKey = db.room.roomKey,
                                peerStatus = repository.getPeerOnlineSnapshot(),
                            )
                            send(Frame.Text(json.encodeToString(connectedPayload)))

                            for (frame in incoming) {
                                if (frame is Frame.Text) {
                                    if (frame.readText() == "ping") {
                                        send(Frame.Text("pong"))
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            // Client disconnected
                        } finally {
                            wsHub.disconnect(this)
                        }
                    }
                }
            }

            server = instance
            instance.start(wait = false)
            _state.value = ServerRuntimeState(running = true, port = port, error = null)
        } catch (t: Throwable) {
            server = null
            _state.value = ServerRuntimeState(
                running = false,
                port = port,
                error = t.message ?: "Не удалось запустить сервер Ktor CIO на порту $port",
            )
        }
    }

    @Synchronized
    fun stop() {
        try {
            server?.stop(gracePeriodMillis = 300, timeoutMillis = 1500)
        } catch (_: Exception) {
            // Best-effort stop
        } finally {
            server = null
            _state.value = _state.value.copy(running = false)
        }
    }

    private suspend fun requireUser(call: ApplicationCall): UserRecord {
        val authHeader = call.request.headers[HttpHeaders.Authorization]
        val xToken = call.request.headers["X-Auth-Token"]
        val queryToken = call.request.queryParameters["token"]

        val rawToken = when {
            authHeader != null && authHeader.lowercase().startsWith("bearer ") ->
                authHeader.substring(7).trim()
            !xToken.isNullOrBlank() -> xToken.trim()
            !queryToken.isNullOrBlank() -> queryToken.trim()
            else -> null
        }

        if (rawToken.isNullOrBlank()) {
            throw MeshApiException(401, "Missing authentication token")
        }
        return repository.authenticateToken(rawToken)
            ?: throw MeshApiException(401, "Invalid or expired token")
    }

    private suspend inline fun handleApi(
        call: ApplicationCall,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: MeshApiException) {
            val status = HttpStatusCode.fromValue(e.statusCode)
            call.respond(status, ErrorResponse(e.message ?: "API Error"))
        } catch (e: Exception) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(e.message ?: "Invalid request"),
            )
        }
    }
}
