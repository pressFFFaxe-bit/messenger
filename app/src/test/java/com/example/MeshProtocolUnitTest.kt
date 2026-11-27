package com.example

import com.example.data.MeshCrypto
import com.example.data.MeshMessage
import com.example.data.PushRequest
import com.example.data.WsEventPayload
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MeshProtocolUnitTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    @Test
    fun roomAndDeviceKeyFormatsMatchBridgePy() {
        val roomKey = MeshCrypto.generateRoomKey()
        val deviceKey = MeshCrypto.generateDeviceKey()

        assertTrue(Regex("^ROOM-[0-9A-F]{4}-[0-9A-F]{4}$").matches(roomKey))
        assertTrue(Regex("^DEV-[0-9A-F]{6}$").matches(deviceKey))
    }

    @Test
    fun pbkdf2HmacSha256VerifiesPasswordsCorrectly() {
        val (salt, hash) = MeshCrypto.hashPassword("secret-pass-42")
        assertEquals(32, salt.length)
        assertEquals(64, hash.length)
        assertTrue(MeshCrypto.verifyPassword("secret-pass-42", salt, hash))
        assertFalse(MeshCrypto.verifyPassword("wrong-pass", salt, hash))
    }

    @Test
    fun endpointNormalizationAndCgnatDetectionWork() {
        assertEquals("100.64.12.34:8000", MeshCrypto.normalizeEndpoint("http://100.64.12.34:8000/api/gossip"))
        assertEquals("http://100.64.12.34:8000/api/push", MeshCrypto.endpointToUrl("100.64.12.34:8000", "/api/push"))
        assertTrue(MeshCrypto.isTailscaleCgnatIp("100.64.0.1"))
        assertTrue(MeshCrypto.isTailscaleCgnatIp("100.127.255.254"))
        assertFalse(MeshCrypto.isTailscaleCgnatIp("100.128.0.1"))
        assertFalse(MeshCrypto.isTailscaleCgnatIp("192.168.1.10"))
    }

    @Test
    fun pathTraversalIsBlocked() {
        val tempDir = Files.createTempDirectory("meshchat_test").toFile()
        try {
            assertNull(MeshCrypto.resolveSafeChild(tempDir, "../db.json"))
            assertNull(MeshCrypto.resolveSafeChild(tempDir, ".."))
            val safe = MeshCrypto.resolveSafeChild(tempDir, "abc123_thumb.jpg")
            assertEquals(File(tempDir.canonicalFile, "abc123_thumb.jpg"), safe)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun jsonWireFormatMatchesBridgePySnakeCase() {
        val msg = MeshMessage(
            uuid = "11111111-2222-3333-4444-555555555555",
            timestampUtc = "2026-11-27T12:00:00.000000Z",
            senderName = "Pixel",
            senderEndpoint = "100.64.1.2:8000",
            type = "text",
            content = "Привет, mesh!",
        )
        val pushRaw = json.encodeToString(
            PushRequest(roomKey = "ROOM-ABCD-1234", action = "message", message = msg)
        )
        assertTrue(pushRaw.contains("\"room_key\":\"ROOM-ABCD-1234\""))
        assertTrue(pushRaw.contains("\"timestamp_utc\":\"2026-11-27T12:00:00.000000Z\""))
        assertTrue(pushRaw.contains("\"sender_name\":\"Pixel\""))
        assertTrue(pushRaw.contains("\"sender_endpoint\":\"100.64.1.2:8000\""))

        val wsRaw = json.encodeToString(WsEventPayload(event = "new_message", message = msg))
        assertTrue(wsRaw.contains("\"event\":\"new_message\""))
    }
}
