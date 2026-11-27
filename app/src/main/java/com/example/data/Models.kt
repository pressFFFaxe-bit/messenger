package com.example.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class MeshDb(
    val users: List<UserRecord> = emptyList(),
    val sessions: Map<String, String> = emptyMap(),
    val room: RoomState = RoomState(),
    val messages: List<MeshMessage> = emptyList(),
    val tombstones: List<String> = emptyList(),
)

@Serializable
data class UserRecord(
    val login: String,
    val salt: String,
    @SerialName("password_hash") val passwordHash: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_key") val deviceKey: String,
    val endpoint: String,
) {
    fun toPublicUser(): PublicUser = PublicUser(
        login = login,
        deviceName = deviceName,
        deviceKey = deviceKey,
        endpoint = endpoint,
    )
}

@Serializable
data class PublicUser(
    val login: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_key") val deviceKey: String,
    val endpoint: String,
)

@Serializable
data class RoomState(
    @SerialName("room_key") val roomKey: String? = null,
    val peers: List<PeerEntry> = emptyList(),
)

@Serializable
data class PeerEntry(
    @SerialName("device_key") val deviceKey: String,
    @SerialName("device_name") val deviceName: String,
    val endpoint: String,
    @SerialName("last_seen") val lastSeen: Double = 0.0,
)

@Serializable
data class PeerStatusEntry(
    @SerialName("device_key") val deviceKey: String,
    @SerialName("device_name") val deviceName: String,
    val endpoint: String,
    @SerialName("last_seen") val lastSeen: Double = 0.0,
    @SerialName("is_self") val isSelf: Boolean = false,
    val online: Boolean = false,
)

@Serializable
data class MeshMessage(
    val uuid: String,
    @SerialName("timestamp_utc") val timestampUtc: String,
    @SerialName("sender_name") val senderName: String,
    @SerialName("sender_endpoint") val senderEndpoint: String,
    val type: String = "text",
    val content: String = "",
    @SerialName("thumb_file") val thumbFile: String? = null,
    @SerialName("original_file") val originalFile: String? = null,
)

@Serializable
data class RegisterRequest(
    val login: String,
    val password: String,
    @SerialName("device_name") val deviceName: String,
    val endpoint: String,
)

@Serializable
data class RegisterResponse(
    val token: String,
    @SerialName("device_key") val deviceKey: String,
    val user: PublicUser,
)

@Serializable
data class LoginRequest(
    val login: String,
    val password: String,
    @SerialName("device_name") val deviceName: String? = null,
    val endpoint: String? = null,
)

@Serializable
data class LoginResponse(
    val token: String,
    @SerialName("device_key") val deviceKey: String,
    val user: PublicUser,
    val room: RoomState,
)

@Serializable
data class AuthMeResponse(
    val login: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_key") val deviceKey: String,
    val endpoint: String,
    @SerialName("room_key") val roomKey: String? = null,
)

@Serializable
data class RoomCreateResponse(
    @SerialName("room_key") val roomKey: String,
    val peers: List<PeerEntry>,
)

@Serializable
data class RoomJoinRequest(
    @SerialName("room_key") val roomKey: String,
    @SerialName("peer_endpoint") val peerEndpoint: String,
)

@Serializable
data class RoomJoinResponse(
    @SerialName("room_key") val roomKey: String,
    val peers: List<PeerEntry>,
)

@Serializable
data class RoomStatusResponse(
    @SerialName("room_key") val roomKey: String? = null,
    val peers: List<PeerStatusEntry> = emptyList(),
)

@Serializable
data class GossipRequest(
    @SerialName("room_key") val roomKey: String,
    val peers: List<PeerEntry> = emptyList(),
    @SerialName("sender_device_key") val senderDeviceKey: String? = null,
)

@Serializable
data class GossipResponse(
    @SerialName("room_key") val roomKey: String,
    val peers: List<PeerEntry>,
)

@Serializable
data class PushRequest(
    @SerialName("room_key") val roomKey: String? = null,
    val action: String? = null,
    val message: MeshMessage? = null,
    @SerialName("thumb_b64") val thumbB64: String? = null,
    val tombstones: List<String> = emptyList(),
)

@Serializable
data class PushResponse(
    val status: String,
    val inserted: Boolean? = null,
    @SerialName("tombstones_added") val tombstonesAdded: Int? = null,
)

@Serializable
data class ManifestItem(
    val uuid: String,
    @SerialName("timestamp_utc") val timestampUtc: String,
    val type: String,
    @SerialName("thumb_file") val thumbFile: String? = null,
)

@Serializable
data class SyncManifestResponse(
    @SerialName("room_key") val roomKey: String? = null,
    val messages: List<ManifestItem> = emptyList(),
    val tombstones: List<String> = emptyList(),
)

@Serializable
data class MessagesResponse(
    val messages: List<MeshMessage> = emptyList(),
)

@Serializable
data class SendTextRequest(
    val content: String,
)

@Serializable
data class SendMessageResponse(
    val status: String,
    val message: MeshMessage,
)

@Serializable
data class ClearChatResponse(
    val status: String,
    @SerialName("cleared_count") val clearedCount: Int,
)

@Serializable
data class TailscaleIpResponse(
    @SerialName("tailscale_ip") val tailscaleIp: String? = null,
    @SerialName("tailscale_ips") val tailscaleIps: List<String> = emptyList(),
    @SerialName("local_ips") val localIps: List<String> = emptyList(),
    @SerialName("suggested_endpoint") val suggestedEndpoint: String? = null,
)

@Serializable
data class ErrorResponse(
    val detail: String,
)

@Serializable
data class WsEventPayload(
    val event: String,
    @SerialName("room_key") val roomKey: String? = null,
    val peers: List<PeerEntry>? = null,
    @SerialName("peer_status") val peerStatus: Map<String, Boolean>? = null,
    val message: MeshMessage? = null,
    val tombstones: List<String>? = null,
    @SerialName("device_key") val deviceKey: String? = null,
    val online: Boolean? = null,
)

@Serializable
data class LocalSessionSnapshot(
    val token: String? = null,
    val hostname: String = "meshchat-android",
)
