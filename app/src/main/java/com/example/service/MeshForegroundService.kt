package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.MeshChatApplication
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground Service (dataSync) with PARTIAL_WAKE_LOCK to keep the embedded Tailscale tsnet node,
 * Ktor CIO server (:8000), WebSocket hub, and 10s P2P gossip loop alive on Samsung One UI
 * even when the screen turns off.
 */
class MeshForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "meshchat_p2p_node_channel"
        const val NOTIFICATION_ID = 8001
        const val ACTION_START = "com.example.meshchat.action.START"
        const val ACTION_STOP = "com.example.meshchat.action.STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _wakeLockHeld = MutableStateFlow(false)
        val wakeLockHeld: StateFlow<Boolean> = _wakeLockHeld.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdownNodeAndStop()
            return START_NOT_STICKY
        }

        val container = (application as MeshChatApplication).container
        acquirePartialWakeLock()

        val initialNotification = buildNotification(
            endpoint = container.tsnetManager.state.value.suggestedEndpoint ?: "127.0.0.1:8000",
            roomKey = container.repository.dbFlow.value.room.roomKey,
            onlineCount = container.repository.peerOnlineFlow.value.count { it.value },
            tsnetActive = container.tsnetManager.state.value.isUsingTsnetDialer,
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        _isRunning.value = true
        container.ktorServer.start(port = 8000)
        container.syncEngine.startBackgroundLoops()

        observeStatusForNotification()
        return START_STICKY
    }

    private fun observeStatusForNotification() {
        val container = (application as MeshChatApplication).container
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        serviceScope.launch {
            combine(
                container.tsnetManager.state,
                container.repository.dbFlow,
                container.repository.peerOnlineFlow,
            ) { tsnet, db, onlineMap ->
                Triple(
                    tsnet.suggestedEndpoint ?: "127.0.0.1:8000",
                    db.room.roomKey,
                    onlineMap.count { it.value } to tsnet.isUsingTsnetDialer,
                )
            }.collect { (endpoint, roomKey, peerAndTsnet) ->
                val (onlineCount, tsnetActive) = peerAndTsnet
                nm.notify(
                    NOTIFICATION_ID,
                    buildNotification(endpoint, roomKey, onlineCount, tsnetActive),
                )
            }
        }
    }

    private fun acquirePartialWakeLock() {
        if (wakeLock?.isHeld == true) {
            _wakeLockHeld.value = true
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "MeshChat:P2PNodeWakeLock",
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
        wakeLock = lock
        _wakeLockHeld.value = lock.isHeld
    }

    private fun releasePartialWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
            // Ignore release errors
        } finally {
            wakeLock = null
            _wakeLockHeld.value = false
        }
    }

    private fun shutdownNodeAndStop() {
        val container = (application as MeshChatApplication).container
        container.syncEngine.stopBackgroundLoops()
        container.ktorServer.stop()
        container.tsnetManager.stop()
        releasePartialWakeLock()
        _isRunning.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        endpoint: String,
        roomKey: String?,
        onlineCount: Int,
        tsnetActive: Boolean,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MeshForegroundService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val modeLabel = if (tsnetActive) "tsnet userspace" else "Ktor CIO :8000"
        val roomPart = if (!roomKey.isNullOrBlank()) "$roomKey • пиров онлайн: $onlineCount" else "Ожидание комнаты"
        val body = "$modeLabel ($endpoint) • $roomPart"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notification_action_stop),
                stopIntent,
            )
            .build()
    }

    override fun onDestroy() {
        releasePartialWakeLock()
        _isRunning.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
