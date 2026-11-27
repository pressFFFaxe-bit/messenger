package com.example.data

import android.content.Context
import android.util.Base64
import com.example.network.WebSocketHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MeshApiException(val statusCode: Int, message: String) : Exception(message)

/**
 * Thread-safe local persistence layer matching bridge.py's db.json + uploads/ layout 1-to-1.
 */
class MeshRepository(
    context: Context,
    private val json: Json,
    private val wsHub: WebSocketHub,
) {
    val filesRoot: File = context.filesDir
    val dbFile: File = File(filesRoot, "db.json")
    val sessionFile: File = File(filesRoot, "ui_session.json")
    val uploadsDir: File = File(filesRoot, "uploads")
    val originalsDir: File = File(uploadsDir, "originals")
    val thumbsDir: File = File(uploadsDir, "thumbs")

    private val dbMutex = Mutex()
    private val peerOnlineMap = ConcurrentHashMap<String, Boolean>()

    private val _dbFlow = MutableStateFlow(MeshDb())
    val dbFlow: StateFlow<MeshDb> = _dbFlow.asStateFlow()

    private val _peerOnlineFlow = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val peerOnlineFlow: StateFlow<Map<String, Boolean>> = _peerOnlineFlow.asStateFlow()

    init {
        originalsDir.mkdirs()
        thumbsDir.mkdirs()
        _dbFlow.value = readDbSync()
    }

    private fun ensureShape(db: MeshDb): MeshDb = db.copy(
        tombstones = db.tombstones.distinct(),
        messages = sortMessages(db.messages),
    )

    private fun sortMessages(messages: List<MeshMessage>): List<MeshMessage> =
        messages.sortedWith(compareBy<MeshMessage>({ it.timestampUtc }, { it.uuid }))

    private fun readDbSync(): MeshDb {
        if (!dbFile.exists()) {
            val initial = MeshDb()
            writeDbSync(initial)
            return initial
        }
        return try {
            val raw = dbFile.readText(Charsets.UTF_8)
            ensureShape(json.decodeFromString(MeshDb.serializer(), raw))
        } catch (_: Exception) {
            MeshDb()
        }
    }

    private fun writeDbSync(data: MeshDb) {
        val shaped = ensureShape(data)
        val tmpFile = File(filesRoot, "db.json.tmp")
        tmpFile.writeText(json.encodeToString(shaped), Charsets.UTF_8)
        if (!tmpFile.renameTo(dbFile)) {
            dbFile.writeText(json.encodeToString(shaped), Charsets.UTF_8)
            tmpFile.delete()
        }
        _dbFlow.value = shaped
    }

    suspend fun readDb(): MeshDb = withContext(Dispatchers.IO) {
        dbMutex.withLock { readDbSync() }
    }

    suspend fun loadSessionSnapshot(): LocalSessionSnapshot = withContext(Dispatchers.IO) {
        if (!sessionFile.exists()) return@withContext LocalSessionSnapshot()
        try {
            json.decodeFromString(LocalSessionSnapshot.serializer(), sessionFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            LocalSessionSnapshot()
        }
    }

    suspend fun saveSessionSnapshot(snapshot: LocalSessionSnapshot) = withContext(Dispatchers.IO) {
        val tmp = File(filesRoot, "ui_session.json.tmp")
        tmp.writeText(json.encodeToString(snapshot), Charsets.UTF_8)
        if (!tmp.renameTo(sessionFile)) {
            sessionFile.writeText(json.encodeToString(snapshot), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun getPeerOnlineSnapshot(): Map<String, Boolean> = HashMap(peerOnlineMap)

    fun isPeerOnline(deviceKey: String): Boolean = peerOnlineMap[deviceKey] == true

    suspend fun updatePeerOnline(deviceKey: String, isOnline: Boolean) {
        val prev = peerOnlineMap.put(deviceKey, isOnline)
        _peerOnlineFlow.value = HashMap(peerOnlineMap)
        if (prev != isOnline) {
            wsHub.broadcast(
                WsEventPayload(
                    event = "peer_status",
                    deviceKey = deviceKey,
                    online = isOnline,
                )
            )
        }
    }

    fun clearPeerOnlineStatus() {
        peerOnlineMap.clear()
        _peerOnlineFlow.value = emptyMap()
    }

    fun buildPeerEntry(user: UserRecord, lastSeen: Double = MeshCrypto.nowEpochSeconds()): PeerEntry =
        PeerEntry(
            deviceKey = user.deviceKey,
            deviceName = user.deviceName,
            endpoint = user.endpoint,
            lastSeen = lastSeen,
        )

    fun mergePeerLists(existing: List<PeerEntry>, incoming: List<PeerEntry>): List<PeerEntry> {
        val byKey = LinkedHashMap<String, PeerEntry>()
        for (peer in existing + incoming) {
            val dkey = peer.deviceKey.trim()
            val ep = MeshCrypto.normalizeEndpoint(peer.endpoint)
            if (dkey.isEmpty() || ep.isEmpty()) continue
            val candidate = PeerEntry(
                deviceKey = dkey,
                deviceName = peer.deviceName.ifBlank { dkey },
                endpoint = ep,
                lastSeen = peer.lastSeen,
            )
            val prev = byKey[dkey]
            if (prev == null || candidate.lastSeen >= prev.lastSeen) {
                byKey[dkey] = candidate
            }
        }
        return byKey.values.toList()
    }

    fun getOtherPeers(db: MeshDb, excludeDeviceKey: String? = null): List<PeerEntry> {
        val myKeys = db.users.map { it.deviceKey }.toMutableSet()
        if (excludeDeviceKey != null) myKeys.add(excludeDeviceKey)
        return db.room.peers.filter { it.deviceKey !in myKeys }
    }

    suspend fun authenticateToken(rawToken: String?): UserRecord? {
        if (rawToken.isNullOrBlank()) return null
        val db = readDb()
        val deviceKey = db.sessions[rawToken.trim()] ?: return null
        return db.users.firstOrNull { it.deviceKey == deviceKey }
    }

    suspend fun registerUser(req: RegisterRequest): RegisterResponse = withContext(Dispatchers.IO) {
        val login = req.login.trim()
        val deviceName = req.deviceName.trim()
        val endpoint = MeshCrypto.normalizeEndpoint(req.endpoint)
        if (login.isEmpty() || req.password.isEmpty() || deviceName.isEmpty() || endpoint.length < 3) {
            throw MeshApiException(400, "Логин, пароль, имя устройства и endpoint обязательны")
        }

        val (saltHex, pwHash) = MeshCrypto.hashPassword(req.password)
        val token = MeshCrypto.generateToken()

        val record = dbMutex.withLock {
            val db = readDbSync()
            if (db.users.any { it.login == login }) {
                throw MeshApiException(409, "Пользователь с таким логином уже существует")
            }
            var deviceKey = MeshCrypto.generateDeviceKey()
            while (db.users.any { it.deviceKey == deviceKey }) {
                deviceKey = MeshCrypto.generateDeviceKey()
            }
            val userRecord = UserRecord(
                login = login,
                salt = saltHex,
                passwordHash = pwHash,
                deviceName = deviceName,
                deviceKey = deviceKey,
                endpoint = endpoint,
            )
            val updatedPeers = if (db.room.roomKey != null) {
                mergePeerLists(db.room.peers, listOf(buildPeerEntry(userRecord)))
            } else {
                db.room.peers
            }
            writeDbSync(
                db.copy(
                    users = db.users + userRecord,
                    sessions = db.sessions + (token to deviceKey),
                    room = db.room.copy(peers = updatedPeers),
                )
            )
            userRecord
        }

        RegisterResponse(
            token = token,
            deviceKey = record.deviceKey,
            user = record.toPublicUser(),
        )
    }

    suspend fun loginUser(req: LoginRequest): LoginResponse = withContext(Dispatchers.IO) {
        val login = req.login.trim()
        val token = MeshCrypto.generateToken()

        val (updatedUser, roomSnapshot) = dbMutex.withLock {
            val db = readDbSync()
            val idx = db.users.indexOfFirst { it.login == login }
            if (idx < 0) {
                throw MeshApiException(401, "Неверный логин или пароль")
            }
            val existing = db.users[idx]
            if (!MeshCrypto.verifyPassword(req.password, existing.salt, existing.passwordHash)) {
                throw MeshApiException(401, "Неверный логин или пароль")
            }
            val updated = existing.copy(
                deviceName = req.deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: existing.deviceName,
                endpoint = req.endpoint?.let { MeshCrypto.normalizeEndpoint(it) }
                    ?.takeIf { it.isNotEmpty() } ?: existing.endpoint,
            )
            val newUsers = db.users.toMutableList().apply { this[idx] = updated }
            val updatedPeers = if (db.room.roomKey != null) {
                mergePeerLists(db.room.peers, listOf(buildPeerEntry(updated)))
            } else {
                db.room.peers
            }
            val updatedRoom = db.room.copy(peers = updatedPeers)
            writeDbSync(
                db.copy(
                    users = newUsers,
                    sessions = db.sessions + (token to updated.deviceKey),
                    room = updatedRoom,
                )
            )
            updated to updatedRoom
        }

        LoginResponse(
            token = token,
            deviceKey = updatedUser.deviceKey,
            user = updatedUser.toPublicUser(),
            room = roomSnapshot,
        )
    }

    suspend fun updateCurrentUserEndpoint(deviceKey: String, newEndpoint: String) = withContext(Dispatchers.IO) {
        val normalized = MeshCrypto.normalizeEndpoint(newEndpoint)
        if (normalized.isEmpty()) return@withContext
        dbMutex.withLock {
            val db = readDbSync()
            val idx = db.users.indexOfFirst { it.deviceKey == deviceKey }
            if (idx < 0) return@withLock
            val updated = db.users[idx].copy(endpoint = normalized)
            val newUsers = db.users.toMutableList().apply { this[idx] = updated }
            val updatedPeers = if (db.room.roomKey != null) {
                mergePeerLists(db.room.peers, listOf(buildPeerEntry(updated)))
            } else {
                db.room.peers
            }
            writeDbSync(db.copy(users = newUsers, room = db.room.copy(peers = updatedPeers)))
        }
    }

    suspend fun createRoom(user: UserRecord): RoomCreateResponse = withContext(Dispatchers.IO) {
        val roomKey = MeshCrypto.generateRoomKey()
        val selfPeer = buildPeerEntry(user)

        dbMutex.withLock {
            val db = readDbSync()
            writeDbSync(
                db.copy(
                    room = RoomState(
                        roomKey = roomKey,
                        peers = listOf(selfPeer),
                    )
                )
            )
        }
        clearPeerOnlineStatus()
        wsHub.broadcast(
            WsEventPayload(
                event = "room_updated",
                roomKey = roomKey,
                peers = listOf(selfPeer),
            )
        )
        RoomCreateResponse(roomKey = roomKey, peers = listOf(selfPeer))
    }

    suspend fun setRoomAndPeers(roomKey: String, peers: List<PeerEntry>): List<PeerEntry> =
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                val db = readDbSync()
                val merged = mergePeerLists(emptyList(), peers)
                writeDbSync(db.copy(room = RoomState(roomKey = roomKey, peers = merged)))
                merged
            }
        }

    suspend fun mergeRemotePeers(remotePeers: List<PeerEntry>): List<PeerEntry> =
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                val db = readDbSync()
                val merged = mergePeerLists(db.room.peers, remotePeers)
                writeDbSync(db.copy(room = db.room.copy(peers = merged)))
                merged
            }
        }

    suspend fun refreshLocalPeersTimestamp(): Pair<String?, List<PeerEntry>> =
        withContext(Dispatchers.IO) {
            dbMutex.withLock {
                val db = readDbSync()
                val rk = db.room.roomKey ?: return@withLock (null to emptyList())
                val now = MeshCrypto.nowEpochSeconds()
                val selfEntries = db.users.map { buildPeerEntry(it, lastSeen = now) }
                val merged = mergePeerLists(db.room.peers, selfEntries)
                writeDbSync(db.copy(room = db.room.copy(peers = merged)))
                rk to merged
            }
        }

    suspend fun handleIncomingGossip(req: GossipRequest): GossipResponse = withContext(Dispatchers.IO) {
        val (localRoomKey, merged) = dbMutex.withLock {
            val db = readDbSync()
            val rk = db.room.roomKey
            if (rk.isNullOrBlank() || rk != req.roomKey.trim()) {
                throw MeshApiException(403, "Room key mismatch")
            }
            val now = MeshCrypto.nowEpochSeconds()
            val selfUpdates = db.users.map { buildPeerEntry(it, lastSeen = now) }
            val mergedPeers = mergePeerLists(db.room.peers, req.peers + selfUpdates)
            writeDbSync(db.copy(room = db.room.copy(peers = mergedPeers)))
            rk to mergedPeers
        }

        if (!req.senderDeviceKey.isNullOrBlank()) {
            updatePeerOnline(req.senderDeviceKey, true)
        }
        GossipResponse(roomKey = localRoomKey, peers = merged)
    }

    suspend fun getRoomStatus(user: UserRecord): RoomStatusResponse {
        val db = readDb()
        val peersWithStatus = db.room.peers.map { peer ->
            val isSelf = peer.deviceKey == user.deviceKey
            PeerStatusEntry(
                deviceKey = peer.deviceKey,
                deviceName = peer.deviceName,
                endpoint = peer.endpoint,
                lastSeen = peer.lastSeen,
                isSelf = isSelf,
                online = if (isSelf) true else isPeerOnline(peer.deviceKey),
            )
        }
        return RoomStatusResponse(
            roomKey = db.room.roomKey,
            peers = peersWithStatus,
        )
    }

    suspend fun createLocalMessage(
        user: UserRecord,
        msgType: String,
        content: String,
        thumbFile: String? = null,
        originalFile: String? = null,
    ): MeshMessage = withContext(Dispatchers.IO) {
        val msg = MeshMessage(
            uuid = UUID.randomUUID().toString(),
            timestampUtc = MeshCrypto.utcNowIso(),
            senderName = user.deviceName,
            senderEndpoint = user.endpoint,
            type = if (msgType == "image") "image" else "text",
            content = content,
            thumbFile = thumbFile,
            originalFile = originalFile,
        )
        dbMutex.withLock {
            val db = readDbSync()
            if (msg.uuid !in db.tombstones) {
                writeDbSync(db.copy(messages = sortMessages(db.messages + msg)))
            }
        }
        wsHub.broadcast(WsEventPayload(event = "new_message", message = msg))
        msg
    }

    suspend fun saveIncomingMessage(
        msg: MeshMessage,
        thumbB64: String? = null,
    ): Pair<Boolean, MeshMessage?> = withContext(Dispatchers.IO) {
        if (msg.uuid.isBlank()) return@withContext (false to null)
        val normalized = MeshMessage(
            uuid = msg.uuid,
            timestampUtc = msg.timestampUtc.ifBlank { MeshCrypto.utcNowIso() },
            senderName = msg.senderName.ifBlank { "Unknown" },
            senderEndpoint = MeshCrypto.normalizeEndpoint(msg.senderEndpoint),
            type = if (msg.type == "image") "image" else "text",
            content = msg.content,
            thumbFile = msg.thumbFile?.let { File(it).name }?.takeIf { it.isNotBlank() },
            originalFile = msg.originalFile?.let { File(it).name }?.takeIf { it.isNotBlank() },
        )

        val inserted = dbMutex.withLock {
            val db = readDbSync()
            if (normalized.uuid in db.tombstones || db.messages.any { it.uuid == normalized.uuid }) {
                false
            } else {
                writeDbSync(db.copy(messages = sortMessages(db.messages + normalized)))
                true
            }
        }
        if (!inserted) return@withContext (false to null)

        if (normalized.type == "image" && !normalized.thumbFile.isNullOrBlank() && !thumbB64.isNullOrBlank()) {
            val thumbTarget = MeshCrypto.resolveSafeChild(thumbsDir, normalized.thumbFile)
            if (thumbTarget != null && !thumbTarget.isFile) {
                try {
                    val decoded = Base64.decode(thumbB64, Base64.DEFAULT)
                    val tmp = File(thumbsDir, "${normalized.thumbFile}.tmp")
                    tmp.writeBytes(decoded)
                    if (!tmp.renameTo(thumbTarget)) {
                        thumbTarget.writeBytes(decoded)
                        tmp.delete()
                    }
                } catch (_: Exception) {
                    // Fallback download will repair missing thumbnail
                }
            }
        }

        wsHub.broadcast(WsEventPayload(event = "new_message", message = normalized))
        true to normalized
    }

    suspend fun applyTombstones(uuids: List<String>): List<String> = withContext(Dispatchers.IO) {
        if (uuids.isEmpty()) return@withContext emptyList()
        val added = mutableListOf<String>()
        val removedMessages = mutableListOf<MeshMessage>()

        dbMutex.withLock {
            val db = readDbSync()
            val existingTombs = db.tombstones.toMutableSet()
            val newTombList = db.tombstones.toMutableList()
            for (u in uuids) {
                if (u.isNotBlank() && existingTombs.add(u)) {
                    newTombList.add(u)
                    added.add(u)
                }
            }
            val kept = mutableListOf<MeshMessage>()
            for (m in db.messages) {
                if (m.uuid in existingTombs) {
                    removedMessages.add(m)
                } else {
                    kept.add(m)
                }
            }
            if (added.isNotEmpty() || removedMessages.isNotEmpty()) {
                writeDbSync(db.copy(messages = kept, tombstones = newTombList))
            }
        }

        for (msg in removedMessages) {
            deleteMessageFiles(msg)
        }

        if (added.isNotEmpty() || removedMessages.isNotEmpty()) {
            wsHub.broadcast(
                WsEventPayload(
                    event = "chat_cleared",
                    tombstones = added.ifEmpty { uuids },
                )
            )
        }
        added
    }

    suspend fun clearChat(): List<String> = withContext(Dispatchers.IO) {
        val removedUuids = mutableListOf<String>()
        dbMutex.withLock {
            val db = readDbSync()
            val existingTombs = db.tombstones.toMutableSet()
            val newTombs = db.tombstones.toMutableList()
            for (m in db.messages) {
                if (m.uuid.isNotBlank() && existingTombs.add(m.uuid)) {
                    newTombs.add(m.uuid)
                    removedUuids.add(m.uuid)
                }
            }
            writeDbSync(db.copy(messages = emptyList(), tombstones = newTombs))
        }

        originalsDir.listFiles()?.forEach { if (it.isFile) it.delete() }
        thumbsDir.listFiles()?.forEach { if (it.isFile) it.delete() }

        wsHub.broadcast(
            WsEventPayload(
                event = "chat_cleared",
                tombstones = removedUuids,
            )
        )
        removedUuids
    }

    suspend fun storeUploadedImageBytes(
        originalFilename: String?,
        originalBytes: ByteArray,
        thumbFilename: String?,
        thumbBytes: ByteArray?,
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        if (originalBytes.isEmpty()) {
            throw MeshApiException(400, "Пустой файл изображения")
        }
        val fileId = UUID.randomUUID().toString().replace("-", "").take(12)
        val origSafe = MeshCrypto.sanitizeFilename(originalFilename, ".jpg")
        val origName = "${fileId}_${origSafe}"
        val origTarget = MeshCrypto.resolveSafeChild(originalsDir, origName)
            ?: throw MeshApiException(400, "Недопустимое имя файла")
        origTarget.writeBytes(originalBytes)

        val actualThumbBytes = if (thumbBytes != null && thumbBytes.isNotEmpty()) thumbBytes else originalBytes
        val thumbSafe = MeshCrypto.sanitizeFilename(thumbFilename ?: originalFilename, ".jpg")
        val thumbName = "${fileId}_thumb_${thumbSafe}"
        val thumbTarget = MeshCrypto.resolveSafeChild(thumbsDir, thumbName)
            ?: throw MeshApiException(400, "Недопустимое имя превью")
        thumbTarget.writeBytes(actualThumbBytes)

        origName to thumbName
    }

    fun getThumbFile(filename: String): File? =
        MeshCrypto.resolveSafeChild(thumbsDir, filename)?.takeIf { it.isFile }

    fun getOriginalFile(filename: String): File? =
        MeshCrypto.resolveSafeChild(originalsDir, filename)?.takeIf { it.isFile }

    fun cleanupOldFilesOnce(maxAgeSeconds: Long = 48L * 3600L): Int {
        val cutoffMillis = System.currentTimeMillis() - (maxAgeSeconds * 1000L)
        var removed = 0
        for (dir in listOf(originalsDir, thumbsDir)) {
            dir.listFiles()?.forEach { entry ->
                if (entry.isFile && entry.lastModified() < cutoffMillis) {
                    if (entry.delete()) removed++
                }
            }
        }
        return removed
    }

    private fun deleteMessageFiles(msg: MeshMessage) {
        msg.thumbFile?.let { MeshCrypto.resolveSafeChild(thumbsDir, it)?.delete() }
        msg.originalFile?.let { MeshCrypto.resolveSafeChild(originalsDir, it)?.delete() }
    }
}
