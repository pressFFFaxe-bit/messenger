package com.example.data

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object MeshCrypto {
    const val PBKDF2_ITERATIONS = 100_000
    private const val PBKDF2_KEY_BITS = 256
    private val secureRandom = SecureRandom()
    private val utcFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC)
    private val safeFileRegex = Regex("[^A-Za-z0-9._-]")

    fun utcNowIso(): String = utcFormatter.format(Instant.now())

    fun nowEpochSeconds(): Double = System.currentTimeMillis() / 1000.0

    fun hashPassword(password: String, saltHex: String? = null): Pair<String, String> {
        val saltBytes = if (saltHex != null) {
            hexToBytes(saltHex)
        } else {
            ByteArray(16).also { secureRandom.nextBytes(it) }
        }
        val actualSaltHex = saltHex ?: bytesToHex(saltBytes)
        val spec = PBEKeySpec(
            password.toCharArray(),
            saltBytes,
            PBKDF2_ITERATIONS,
            PBKDF2_KEY_BITS,
        )
        val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val derived = skf.generateSecret(spec).encoded
        spec.clearPassword()
        return actualSaltHex to bytesToHex(derived)
    }

    fun verifyPassword(password: String, saltHex: String, expectedHashHex: String): Boolean {
        return try {
            val (_, computedHex) = hashPassword(password, saltHex)
            MessageDigest.isEqual(
                computedHex.lowercase().toByteArray(Charsets.UTF_8),
                expectedHashHex.lowercase().toByteArray(Charsets.UTF_8),
            )
        } catch (_: Exception) {
            false
        }
    }

    fun generateDeviceKey(): String {
        val bytes = ByteArray(3).also { secureRandom.nextBytes(it) }
        return "DEV-${bytesToHex(bytes).uppercase()}"
    }

    fun generateRoomKey(): String {
        val part1 = ByteArray(2).also { secureRandom.nextBytes(it) }
        val part2 = ByteArray(2).also { secureRandom.nextBytes(it) }
        return "ROOM-${bytesToHex(part1).uppercase()}-${bytesToHex(part2).uppercase()}"
    }

    fun generateToken(): String {
        val bytes = ByteArray(32).also { secureRandom.nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun sanitizeFilename(filename: String?, fallbackExt: String = ".bin"): String {
        val baseName = File(filename ?: "file$fallbackExt").name
        val cleaned = safeFileRegex.replace(baseName, "_").trim('.', '_')
        if (cleaned.isEmpty()) return "file$fallbackExt"
        return cleaned.take(120)
    }

    fun resolveSafeChild(baseDir: File, requestedName: String): File? {
        val safeName = File(requestedName).name
        if (safeName != requestedName || safeName.isBlank() || safeName == "." || safeName == "..") {
            return null
        }
        val baseCanonical = baseDir.canonicalFile
        val targetCanonical = File(baseCanonical, safeName).canonicalFile
        val basePrefix = baseCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
        return if (targetCanonical.path.startsWith(basePrefix)) targetCanonical else null
    }

    fun normalizeEndpoint(endpoint: String): String {
        var value = endpoint.trim().trimEnd('/')
        if (value.startsWith("http://", ignoreCase = true)) {
            value = value.substring(7)
        } else if (value.startsWith("https://", ignoreCase = true)) {
            value = value.substring(8)
        }
        val slashIndex = value.indexOf('/')
        if (slashIndex >= 0) {
            value = value.substring(0, slashIndex)
        }
        return value
    }

    fun endpointToUrl(endpoint: String, path: String): String {
        val clean = endpoint.trim().trimEnd('/')
        val base = if (clean.startsWith("http://", ignoreCase = true) ||
            clean.startsWith("https://", ignoreCase = true)
        ) {
            clean
        } else {
            "http://$clean"
        }
        val suffix = if (path.startsWith("/")) path else "/$path"
        return "$base$suffix"
    }

    fun isTailscaleCgnatIp(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        // 100.64.0.0/10 => first octet == 100, second octet in 64..127
        return octets[0] == 100 && octets[1] in 64..127
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid hex length" }
        return ByteArray(clean.length / 2) { idx ->
            clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }
}
