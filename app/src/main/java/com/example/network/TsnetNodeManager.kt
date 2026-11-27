package com.example.network

import android.content.Context
import com.example.data.MeshCrypto
import com.example.data.TailscaleIpResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.Url
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.lang.reflect.Proxy
import java.net.Inet4Address
import java.net.NetworkInterface

enum class TsnetBackendState {
    Stopped,
    Starting,
    NeedsLogin,
    Running,
    LocalFallback,
    Error,
}

data class TsnetUiState(
    val nativeAarBundled: Boolean = false,
    val backendState: TsnetBackendState = TsnetBackendState.Stopped,
    val hostname: String = "meshchat-android",
    val tailscaleIp: String? = null,
    val localIps: List<String> = emptyList(),
    val authUrl: String? = null,
    val httpProxyPort: Int = 0,
    val socksProxyPort: Int = 0,
    val statusDetail: String = "Узел tsnet не запущен",
    val errorMessage: String? = null,
    val serverPort: Int = 8000,
) {
    val suggestedEndpoint: String?
        get() = when {
            !tailscaleIp.isNullOrBlank() -> "$tailscaleIp:$serverPort"
            localIps.isNotEmpty() -> "${localIps.first()}:$serverPort"
            else -> "127.0.0.1:$serverPort"
        }

    val isReadyForMesh: Boolean
        get() = backendState == TsnetBackendState.Running ||
            backendState == TsnetBackendState.LocalFallback

    val isUsingTsnetDialer: Boolean
        get() = backendState == TsnetBackendState.Running && httpProxyPort > 0
}

/**
 * Manages the in-process libtailscale (tsnet) userspace node WITHOUT Android VpnService.
 *
 * When app/libs/libtailscale.aar (built from tsnet-bridge/ via gomobile) is packaged in the APK:
 *  - Starts tsnet.Server persisting WireGuard state inside filesDir/tsnet
 *  - Exposes interactive browser BrowseToURL and Auth Key (tskey-auth-...) login
 *  - Forwards virtual tsnet :8000 ingress to local Ktor CIO server on 127.0.0.1:8000
 *  - Routes all outbound peer HTTP requests strictly through tsnet.Server.Dial via loopback HTTP proxy
 */
class TsnetNodeManager(
    context: Context,
    private val json: Json,
) {
    val stateDir: File = File(context.filesDir, "tsnet").apply { mkdirs() }

    private val _state = MutableStateFlow(
        TsnetUiState(
            nativeAarBundled = isNativeAarPresent(),
        )
    )
    val state: StateFlow<TsnetUiState> = _state.asStateFlow()

    @Volatile
    private var nativeNode: Any? = null

    @Volatile
    private var cachedClientProxyPort: Int = -1

    @Volatile
    private var cachedPeerClient: HttpClient? = null

    private val clientLock = Any()

    init {
        refreshDetectedIps()
    }

    private fun isNativeAarPresent(): Boolean = try {
        Class.forName("tsnetbridge.Tsnetbridge")
        true
    } catch (_: Throwable) {
        false
    }

    fun refreshDetectedIps(): TailscaleIpResponse {
        val tsIps = mutableListOf<String>()
        val otherIps = mutableListOf<String>()

        _state.value.tailscaleIp?.takeIf { it.isNotBlank() }?.let { tsIps.add(it) }

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (MeshCrypto.isTailscaleCgnatIp(ip)) {
                            if (ip !in tsIps) tsIps.add(ip)
                        } else if (ip !in otherIps) {
                            otherIps.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Network interface enumeration best-effort
        }

        val primaryTs = tsIps.firstOrNull()
        val suggested = when {
            primaryTs != null -> "$primaryTs:8000"
            otherIps.isNotEmpty() -> "${otherIps.first()}:8000"
            else -> "127.0.0.1:8000"
        }

        _state.update { cur ->
            cur.copy(
                tailscaleIp = cur.tailscaleIp ?: primaryTs,
                localIps = otherIps,
            )
        }

        return TailscaleIpResponse(
            tailscaleIp = primaryTs,
            tailscaleIps = tsIps,
            localIps = otherIps,
            suggestedEndpoint = suggested,
        )
    }

    suspend fun startNode(
        hostname: String = "meshchat-android",
        authKey: String = "",
        localPort: Int = 8000,
    ) = withContext(Dispatchers.IO) {
        val cleanHost = hostname.trim().ifEmpty { "meshchat-android" }
        val cleanKey = authKey.trim()

        if (!isNativeAarPresent()) {
            val ips = refreshDetectedIps()
            _state.update {
                it.copy(
                    nativeAarBundled = false,
                    hostname = cleanHost,
                    backendState = TsnetBackendState.LocalFallback,
                    tailscaleIp = ips.tailscaleIp,
                    localIps = ips.localIps,
                    authUrl = if (cleanKey.isEmpty()) "https://login.tailscale.com/admin/machines" else null,
                    statusDetail = if (ips.tailscaleIp != null) {
                        "Локальный режим (обнаружен Tailscale IP ${ips.tailscaleIp})"
                    } else {
                        "Предпросмотр без libtailscale.aar — активен LAN/Local Ktor CIO :$localPort"
                    },
                    errorMessage = null,
                )
            }
            return@withContext
        }

        _state.update {
            it.copy(
                nativeAarBundled = true,
                hostname = cleanHost,
                backendState = TsnetBackendState.Starting,
                errorMessage = null,
                statusDetail = "Инициализация libtailscale (tsnet userspace)...",
            )
        }

        try {
            stopNativeNodeOnly()
            val bridgeClass = Class.forName("tsnetbridge.Tsnetbridge")
            val callbackInterface = Class.forName("tsnetbridge.Callback")
            val newNodeMethod = bridgeClass.getMethod("newNode")
            val node = newNodeMethod.invoke(null)
            nativeNode = node

            val callbackProxy = Proxy.newProxyInstance(
                callbackInterface.classLoader,
                arrayOf(callbackInterface),
            ) { _, method, args ->
                when (method.name) {
                    "onStateChanged" -> {
                        val stateStr = args?.getOrNull(0)?.toString().orEmpty()
                        val ipStr = args?.getOrNull(1)?.toString().orEmpty().ifBlank { null }
                        val httpPort = (args?.getOrNull(2) as? Number)?.toInt() ?: 0
                        val socksPort = (args?.getOrNull(3) as? Number)?.toInt() ?: 0
                        val detail = args?.getOrNull(4)?.toString().orEmpty()
                        val mapped = mapBackendState(stateStr, ipStr)
                        _state.update { cur ->
                            cur.copy(
                                backendState = mapped,
                                tailscaleIp = ipStr ?: cur.tailscaleIp,
                                httpProxyPort = if (httpPort > 0) httpPort else cur.httpProxyPort,
                                socksProxyPort = if (socksPort > 0) socksPort else cur.socksProxyPort,
                                statusDetail = detail.ifBlank { "Состояние tsnet: $stateStr" },
                                errorMessage = null,
                            )
                        }
                    }

                    "onAuthURL" -> {
                        val url = args?.getOrNull(0)?.toString().orEmpty().ifBlank { null }
                        _state.update { cur ->
                            cur.copy(
                                backendState = if (cur.tailscaleIp == null) TsnetBackendState.NeedsLogin else cur.backendState,
                                authUrl = url,
                                statusDetail = "Требуется авторизация Tailscale в браузере",
                            )
                        }
                    }

                    "onError" -> {
                        val msg = args?.getOrNull(0)?.toString().orEmpty()
                        _state.update { cur ->
                            cur.copy(
                                backendState = TsnetBackendState.Error,
                                errorMessage = msg,
                                statusDetail = "Ошибка tsnet",
                            )
                        }
                    }
                }
                null
            }

            val setCallback = node.javaClass.getMethod("setCallback", callbackInterface)
            setCallback.invoke(node, callbackProxy)

            val startMethod = node.javaClass.getMethod(
                "start",
                String::class.java,
                String::class.java,
                String::class.java,
                Long::class.javaPrimitiveType,
            )
            startMethod.invoke(node, stateDir.absolutePath, cleanHost, cleanKey, localPort.toLong())
        } catch (t: Throwable) {
            val rootCause = t.cause ?: t
            _state.update { cur ->
                cur.copy(
                    backendState = TsnetBackendState.Error,
                    errorMessage = rootCause.message ?: "Не удалось запустить tsnet",
                    statusDetail = "Ошибка запуска userspace tsnet",
                )
            }
        }
    }

    fun enableLocalFallback() {
        val ips = refreshDetectedIps()
        _state.update { cur ->
            cur.copy(
                backendState = TsnetBackendState.LocalFallback,
                tailscaleIp = ips.tailscaleIp,
                localIps = ips.localIps,
                statusDetail = "Активен локальный / LAN транспорт (Ktor CIO :${cur.serverPort})",
                errorMessage = null,
            )
        }
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        try {
            nativeNode?.let { node ->
                node.javaClass.getMethod("logout").invoke(node)
            }
        } catch (_: Throwable) {
            // Best-effort logout
        }
        stop()
    }

    fun stop() {
        stopNativeNodeOnly()
        synchronized(clientLock) {
            cachedPeerClient?.close()
            cachedPeerClient = null
            cachedClientProxyPort = -1
        }
        _state.update { cur ->
            cur.copy(
                backendState = TsnetBackendState.Stopped,
                httpProxyPort = 0,
                socksProxyPort = 0,
                authUrl = null,
                statusDetail = "Узел tsnet остановлен",
            )
        }
    }

    private fun stopNativeNodeOnly() {
        try {
            nativeNode?.let { node ->
                node.javaClass.getMethod("stop").invoke(node)
            }
        } catch (_: Throwable) {
            // Ignore shutdown errors
        } finally {
            nativeNode = null
        }
    }

    /**
     * Returns a Ktor CIO HttpClient routed STRICTLY through the tsnet userspace dialer proxy
     * whenever libtailscale tsnet is active, or direct CIO client in LAN/Local fallback mode.
     */
    fun getPeerHttpClient(): HttpClient {
        val desiredPort = if (_state.value.isUsingTsnetDialer) _state.value.httpProxyPort else 0
        synchronized(clientLock) {
            val existing = cachedPeerClient
            if (existing != null && cachedClientProxyPort == desiredPort) {
                return existing
            }
            existing?.close()
            val fresh = HttpClient(CIO) {
                expectSuccess = false
                install(HttpTimeout) {
                    requestTimeoutMillis = 8_000L
                    connectTimeoutMillis = 5_000L
                    socketTimeoutMillis = 8_000L
                }
                install(ContentNegotiation) {
                    json(json)
                }
                engine {
                    if (desiredPort > 0) {
                        proxy = ProxyBuilder.http(Url("http://127.0.0.1:$desiredPort"))
                    }
                }
            }
            cachedPeerClient = fresh
            cachedClientProxyPort = desiredPort
            return fresh
        }
    }

    private fun mapBackendState(raw: String, ip: String?): TsnetBackendState {
        return when {
            raw.equals("Running", ignoreCase = true) || !ip.isNullOrBlank() -> TsnetBackendState.Running
            raw.equals("NeedsLogin", ignoreCase = true) -> TsnetBackendState.NeedsLogin
            raw.equals("NeedsMachineAuth", ignoreCase = true) -> TsnetBackendState.NeedsLogin
            raw.equals("Starting", ignoreCase = true) -> TsnetBackendState.Starting
            raw.equals("Stopped", ignoreCase = true) -> TsnetBackendState.Stopped
            else -> TsnetBackendState.Starting
        }
    }
}
