package com.example.network

import android.util.Base64
import com.example.data.GossipRequest
import com.example.data.GossipResponse
import com.example.data.MeshApiException
import com.example.data.MeshCrypto
import com.example.data.MeshMessage
import com.example.data.MeshRepository
import com.example.data.PeerEntry
import com.example.data.PushRequest
import com.example.data.RoomJoinRequest
import com.example.data.RoomJoinResponse
import com.example.data.SyncManifestResponse
import com.example.data.UserRecord
import com.example.data.WsEventPayload
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 1-to-1 Kotlin port of bridge.py's Gossip, Push, Anti-Entropy Sync,
 * Thumbnail Repair, and 48-hour Media Cleanup engine.
 * All outbound peer requests route through TsnetNodeManager's tsnet dialer.
 */
class MeshSyncEngine(
    private val repository: MeshRepository,
    private val tsnetManager: TsnetNodeManager,
    private val wsHub: WebSocketHub,
) {
    companion object {
        const val GOSSIP_INTERVAL_MS = 10_000L
        const val CLEANUP_INTERVAL_MS = 3_600_000L
        const val MAX_INLINE_THUMB_BYTES = 512 * 1024
    }

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var gossipJob: Job? = null
    private var cleanupJob: Job? = null

    fun startBackgroundLoops() {
        if (gossipJob?.isActive != true) {
            gossipJob = engineScope.launch {
                while (isActive) {
                    try {
                        runGossipAndSyncOnce()
                    } catch (_: Exception) {
                        // Keep gossip loop resilient against transient network errors
                    }
                    delay(GOSSIP_INTERVAL_MS)
                }
            }
        }
        if (cleanupJob?.isActive != true) {
            cleanupJob = engineScope.launch {
                while (isActive) {
                    try {
                        repository.cleanupOldFilesOnce()
                    } catch (_: Exception) {
                        // Ignore cleanup errors
                    }
                    delay(CLEANUP_INTERVAL_MS)
                }
            }
        }
    }

    fun stopBackgroundLoops() {
        gossipJob?.cancel()
        cleanupJob?.cancel()
        gossipJob = null
        cleanupJob = null
    }

    fun launchPushToPeers(payload: PushRequest, excludeDeviceKey: String? = null) {
        engineScope.launch {
            pushPayloadToPeers(payload, excludeDeviceKey)
        }
    }

    fun launchSyncOnce() {
        engineScope.launch {
            try {
                runGossipAndSyncOnce()
            } catch (_: Exception) {
                // Best effort manual sync
            }
        }
    }

    suspend fun joinRoom(req: RoomJoinRequest, user: UserRecord): RoomJoinResponse =
        withContext(Dispatchers.IO) {
            val roomKey = req.roomKey.trim()
            val targetEndpoint = MeshCrypto.normalizeEndpoint(req.peerEndpoint)
            if (roomKey.length < 4 || targetEndpoint.length < 3) {
                throw MeshApiException(400, "Укажите корректный Room Key и Endpoint пира")
            }

            val selfPeer = repository.buildPeerEntry(user)
            val client = tsnetManager.getPeerHttpClient()

            val seedResponse = try {
                client.post(MeshCrypto.endpointToUrl(targetEndpoint, "/api/gossip")) {
                    contentType(ContentType.Application.Json)
                    setBody(
                        GossipRequest(
                            roomKey = roomKey,
                            peers = listOf(selfPeer),
                            senderDeviceKey = user.deviceKey,
                        )
                    )
                }
            } catch (e: Exception) {
                throw MeshApiException(502, "Не удалось связаться с пиром $targetEndpoint: ${e.message}")
            }

            if (!seedResponse.status.isSuccess()) {
                val errBody = runCatching { seedResponse.bodyAsText() }.getOrDefault("")
                throw MeshApiException(
                    seedResponse.status.value,
                    "Пир отклонил подключение к комнате: $errBody",
                )
            }

            val remoteData: GossipResponse = seedResponse.body()
            var mergedPeers = repository.mergePeerLists(listOf(selfPeer), remoteData.peers)
            repository.setRoomAndPeers(roomKey, mergedPeers)

            // Mark seed peer online if present in returned peer list
            mergedPeers.firstOrNull {
                MeshCrypto.normalizeEndpoint(it.endpoint) == targetEndpoint &&
                    it.deviceKey != user.deviceKey
            }?.let { repository.updatePeerOnline(it.deviceKey, true) }

            // Announce ourselves to all other peers returned by the seed node
            val otherPeers = mergedPeers.filter {
                it.deviceKey != user.deviceKey &&
                    MeshCrypto.normalizeEndpoint(it.endpoint) != targetEndpoint
            }
            for (peer in otherPeers) {
                if (peer.endpoint.isBlank()) continue
                try {
                    val gResp = client.post(MeshCrypto.endpointToUrl(peer.endpoint, "/api/gossip")) {
                        contentType(ContentType.Application.Json)
                        setBody(
                            GossipRequest(
                                roomKey = roomKey,
                                peers = mergedPeers,
                                senderDeviceKey = user.deviceKey,
                            )
                        )
                    }
                    if (gResp.status.isSuccess()) {
                        repository.updatePeerOnline(peer.deviceKey, true)
                        val extra: GossipResponse = gResp.body()
                        mergedPeers = repository.mergePeerLists(mergedPeers, extra.peers)
                    } else {
                        repository.updatePeerOnline(peer.deviceKey, false)
                    }
                } catch (_: Exception) {
                    repository.updatePeerOnline(peer.deviceKey, false)
                }
            }

            mergedPeers = repository.setRoomAndPeers(roomKey, mergedPeers)
            wsHub.broadcast(
                WsEventPayload(
                    event = "room_updated",
                    roomKey = roomKey,
                    peers = mergedPeers,
                )
            )
            launchSyncOnce()
            RoomJoinResponse(roomKey = roomKey, peers = mergedPeers)
        }

    suspend fun pushPayloadToPeers(payload: PushRequest, excludeDeviceKey: String? = null) {
        val db = repository.readDb()
        val roomKey = db.room.roomKey ?: return
        val peers = repository.getOtherPeers(db, excludeDeviceKey)
        if (peers.isEmpty()) return

        val body = payload.copy(roomKey = roomKey)
        val client = tsnetManager.getPeerHttpClient()

        coroutineScope {
            peers.map { peer ->
                async {
                    if (peer.endpoint.isBlank()) return@async
                    try {
                        val resp = client.post(MeshCrypto.endpointToUrl(peer.endpoint, "/api/push")) {
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                        if (resp.status.value < 400 && peer.deviceKey.isNotBlank()) {
                            repository.updatePeerOnline(peer.deviceKey, true)
                        }
                    } catch (_: Exception) {
                        if (peer.deviceKey.isNotBlank()) {
                            repository.updatePeerOnline(peer.deviceKey, false)
                        }
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun createAndBroadcastMessage(
        user: UserRecord,
        msgType: String,
        content: String,
        thumbFile: String? = null,
        originalFile: String? = null,
        thumbBytes: ByteArray? = null,
    ): MeshMessage {
        val msg = repository.createLocalMessage(
            user = user,
            msgType = msgType,
            content = content,
            thumbFile = thumbFile,
            originalFile = originalFile,
        )
        val inlineThumb = if (thumbBytes != null && thumbBytes.size <= MAX_INLINE_THUMB_BYTES) {
            Base64.encodeToString(thumbBytes, Base64.NO_WRAP)
        } else {
            null
        }
        launchPushToPeers(
            PushRequest(
                action = "message",
                message = msg,
                thumbB64 = inlineThumb,
            ),
            excludeDeviceKey = user.deviceKey,
        )
        return msg
    }

    suspend fun downloadThumbIfMissing(
        thumbFile: String,
        candidateEndpoints: List<String>,
    ): Boolean = withContext(Dispatchers.IO) {
        val target = MeshCrypto.resolveSafeChild(repository.thumbsDir, thumbFile) ?: return@withContext false
        if (target.isFile) return@withContext true

        val endpoints = candidateEndpoints
            .map { MeshCrypto.normalizeEndpoint(it) }
            .filter { it.isNotBlank() }
            .distinct()
        if (endpoints.isEmpty()) return@withContext false

        val client = tsnetManager.getPeerHttpClient()
        for (ep in endpoints) {
            try {
                val resp = client.get(MeshCrypto.endpointToUrl(ep, "/uploads/thumbs/${target.name}"))
                if (resp.status.isSuccess()) {
                    val bytes = resp.bodyAsBytes()
                    if (bytes.isNotEmpty()) {
                        val tmp = File(repository.thumbsDir, "${target.name}.tmp")
                        tmp.writeBytes(bytes)
                        if (!tmp.renameTo(target)) {
                            target.writeBytes(bytes)
                            tmp.delete()
                        }
                        return@withContext true
                    }
                }
            } catch (_: Exception) {
                continue
            }
        }
        false
    }

    suspend fun downloadOriginalImage(
        senderEndpoint: String,
        originalFilename: String,
    ): File? = withContext(Dispatchers.IO) {
        val target = MeshCrypto.resolveSafeChild(repository.originalsDir, originalFilename)
            ?: return@withContext null
        if (target.isFile) return@withContext target

        val ep = MeshCrypto.normalizeEndpoint(senderEndpoint)
        if (ep.isBlank()) return@withContext null

        val client = tsnetManager.getPeerHttpClient()
        return@withContext try {
            val resp = client.get(MeshCrypto.endpointToUrl(ep, "/api/original/${target.name}"))
            if (resp.status.isSuccess()) {
                val bytes = resp.bodyAsBytes()
                if (bytes.isNotEmpty()) {
                    val tmp = File(repository.originalsDir, "${target.name}.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(target)) {
                        target.writeBytes(bytes)
                        tmp.delete()
                    }
                    target
                } else {
                    null
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun runGossipAndSyncOnce() {
        val (roomKey, peersSnapshot) = repository.refreshLocalPeersTimestamp()
        if (roomKey.isNullOrBlank()) return

        val dbInitial = repository.readDb()
        val myKeys = dbInitial.users.map { it.deviceKey }.toSet()
        val otherPeers = peersSnapshot.filter { it.deviceKey !in myKeys }
        if (otherPeers.isEmpty()) return

        val myDeviceKey = myKeys.firstOrNull()
        val client = tsnetManager.getPeerHttpClient()

        // 1. Gossip with all known peers
        for (peer in otherPeers) {
            if (peer.endpoint.isBlank()) continue
            try {
                val resp = client.post(MeshCrypto.endpointToUrl(peer.endpoint, "/api/gossip")) {
                    contentType(ContentType.Application.Json)
                    setBody(
                        GossipRequest(
                            roomKey = roomKey,
                            peers = peersSnapshot,
                            senderDeviceKey = myDeviceKey,
                        )
                    )
                }
                if (resp.status.isSuccess()) {
                    repository.updatePeerOnline(peer.deviceKey, true)
                    val remote: GossipResponse = resp.body()
                    repository.mergeRemotePeers(remote.peers)
                } else {
                    repository.updatePeerOnline(peer.deviceKey, false)
                }
            } catch (_: Exception) {
                repository.updatePeerOnline(peer.deviceKey, false)
            }
        }

        // 2. Anti-entropy manifest check against online peers
        val dbAfterGossip = repository.readDb()
        val activePeers = repository.getOtherPeers(dbAfterGossip)
            .filter { repository.isPeerOnline(it.deviceKey) }

        for (peer in activePeers) {
            if (peer.endpoint.isBlank()) continue
            val manifest: SyncManifestResponse = try {
                val resp = client.get(MeshCrypto.endpointToUrl(peer.endpoint, "/api/sync/manifest")) {
                    parameter("room_key", roomKey)
                }
                if (!resp.status.isSuccess()) continue
                resp.body()
            } catch (_: Exception) {
                continue
            }

            if (manifest.tombstones.isNotEmpty()) {
                repository.applyTombstones(manifest.tombstones)
            }

            val dbLocal = repository.readDb()
            val localUuids = dbLocal.messages.map { it.uuid }.toMutableSet()
            val localTombs = dbLocal.tombstones.toSet()

            for (item in manifest.messages) {
                if (item.uuid.isBlank() || item.uuid in localUuids || item.uuid in localTombs) {
                    continue
                }
                try {
                    val msgResp = client.get(
                        MeshCrypto.endpointToUrl(peer.endpoint, "/api/sync/message/${item.uuid}")
                    )
                    if (msgResp.status.isSuccess()) {
                        val msgData: MeshMessage = msgResp.body()
                        val (inserted, saved) = repository.saveIncomingMessage(msgData)
                        if (inserted) {
                            localUuids.add(item.uuid)
                            if (saved != null && saved.type == "image" && !saved.thumbFile.isNullOrBlank()) {
                                downloadThumbIfMissing(
                                    saved.thumbFile,
                                    listOf(saved.senderEndpoint, peer.endpoint),
                                )
                            }
                        }
                    }
                } catch (_: Exception) {
                    continue
                }
            }
        }

        // 3. Repair any missing local thumbnails
        val dbCur = repository.readDb()
        val peerEps = repository.getOtherPeers(dbCur).map { it.endpoint }.filter { it.isNotBlank() }
        for (msg in dbCur.messages) {
            if (msg.type == "image" && !msg.thumbFile.isNullOrBlank()) {
                if (repository.getThumbFile(msg.thumbFile) == null) {
                    downloadThumbIfMissing(msg.thumbFile, listOf(msg.senderEndpoint) + peerEps)
                }
            }
        }
    }
}
