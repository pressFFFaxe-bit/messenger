package com.example.network

import com.example.data.WsEventPayload
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Manages active Ktor WebSocket (/ws) clients and emits the exact same JSON events
 * to both remote/local WebSocket subscribers and the native Compose UI.
 */
class WebSocketHub(
    private val json: Json,
) {
    private val mutex = Mutex()
    private val sessions = mutableSetOf<DefaultWebSocketSession>()

    private val _events = MutableSharedFlow<WsEventPayload>(extraBufferCapacity = 64)
    val events: SharedFlow<WsEventPayload> = _events.asSharedFlow()

    suspend fun connect(session: DefaultWebSocketSession) {
        mutex.withLock {
            sessions.add(session)
        }
    }

    suspend fun disconnect(session: DefaultWebSocketSession) {
        mutex.withLock {
            sessions.remove(session)
        }
    }

    suspend fun activeClientCount(): Int = mutex.withLock { sessions.size }

    suspend fun broadcast(payload: WsEventPayload) {
        _events.tryEmit(payload)
        val serialized = json.encodeToString(payload)
        val clients = mutex.withLock { sessions.toList() }
        if (clients.isEmpty()) return

        val dead = mutableListOf<DefaultWebSocketSession>()
        for (session in clients) {
            try {
                session.send(Frame.Text(serialized))
            } catch (_: Exception) {
                dead.add(session)
            }
        }
        if (dead.isNotEmpty()) {
            mutex.withLock {
                sessions.removeAll(dead.toSet())
            }
        }
    }
}
