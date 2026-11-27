package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.MeshUiState
import com.example.ui.components.ErrorBanner
import com.example.ui.components.MeshCard
import com.example.ui.components.MonospaceCopyBox
import com.example.ui.components.ObsidianMeshBackground
import com.example.ui.components.StatusPill
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.MeshDanger
import com.example.ui.theme.SignalCyan

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoomLobbyScreen(
    uiState: MeshUiState,
    onCreateRoom: () -> Unit,
    onJoinRoom: (roomKey: String, peerEndpoint: String) -> Unit,
    onOpenExistingRoom: () -> Unit,
    onOpenTailscaleSettings: () -> Unit,
    onLogout: () -> Unit,
    onCopyToast: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var roomKeyInput by rememberSaveable { mutableStateOf("") }
    var peerEndpointInput by rememberSaveable { mutableStateOf("") }
    val user = uiState.currentUser

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        ObsidianMeshBackground {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 560.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // Top bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.lobby_title),
                                style = MaterialTheme.typography.headlineMedium,
                            )
                            Text(
                                text = if (user != null) "${user.deviceName} • ${user.endpoint}" else "Узел не выбран",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            IconButton(
                                onClick = onOpenTailscaleSettings,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("lobby_tailscale_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SettingsEthernet,
                                    contentDescription = "Настройки Tailscale",
                                    tint = SignalCyan,
                                )
                            }
                            IconButton(
                                onClick = onLogout,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("lobby_logout_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Logout,
                                    contentDescription = stringResource(R.string.lobby_logout),
                                    tint = MeshDanger,
                                )
                            }
                        }
                    }

                    // Identity & Node Telemetry Card
                    MeshCard {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                StatusPill(
                                    label = if (uiState.tsnet.isUsingTsnetDialer) {
                                        "tsnet ${uiState.tsnet.tailscaleIp}"
                                    } else {
                                        "Ktor CIO :${uiState.server.port}"
                                    },
                                    active = uiState.server.running,
                                )
                                StatusPill(
                                    label = if (uiState.wakeLockHeld) "WakeLock активен" else "FGS фон",
                                    active = uiState.foregroundServiceRunning,
                                    warning = !uiState.foregroundServiceRunning,
                                )
                            }

                            if (user != null) {
                                MonospaceCopyBox(
                                    label = stringResource(R.string.lobby_device_key),
                                    value = user.deviceKey,
                                    onCopy = {
                                        clipboard.setText(AnnotatedString(user.deviceKey))
                                        onCopyToast("Device Key ${user.deviceKey} скопирован")
                                    },
                                    testTag = "lobby_copy_device_key",
                                )
                                MonospaceCopyBox(
                                    label = "Endpoint вашего узла",
                                    value = user.endpoint,
                                    onCopy = {
                                        clipboard.setText(AnnotatedString(user.endpoint))
                                        onCopyToast("Endpoint ${user.endpoint} скопирован")
                                    },
                                    testTag = "lobby_copy_endpoint",
                                )
                            }
                        }
                    }

                    if (!uiState.errorMessage.isNullOrBlank()) {
                        ErrorBanner(message = uiState.errorMessage)
                    }

                    // Re-enter existing room if present
                    if (!uiState.roomKey.isNullOrBlank()) {
                        OutlinedButton(
                            onClick = onOpenExistingRoom,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .testTag("lobby_resume_room_button"),
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, SignalCyan),
                        ) {
                            Text("Вернуться в активную комнату ${uiState.roomKey}")
                        }
                    }

                    // Create Room Card
                    MeshCard {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "Новая P2P-комната",
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                text = "Сгенерирует ключ формата ROOM-XXXX-XXXX и зарегистрирует этот узел как стартовый пир.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                onClick = onCreateRoom,
                                enabled = !uiState.isBusy,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp)
                                    .testTag("lobby_create_room_button"),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                if (uiState.isBusy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.AddCircleOutline,
                                        contentDescription = null,
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(stringResource(R.string.lobby_create_room))
                                }
                            }
                        }
                    }

                    // Join Room Card
                    MeshCard {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.GroupAdd,
                                    contentDescription = null,
                                    tint = SignalCyan,
                                )
                                Text(
                                    text = stringResource(R.string.lobby_join_section),
                                    style = MaterialTheme.typography.titleLarge,
                                )
                            }

                            OutlinedTextField(
                                value = roomKeyInput,
                                onValueChange = { roomKeyInput = it.uppercase() },
                                label = { Text(stringResource(R.string.lobby_room_key_label)) },
                                placeholder = {
                                    Text("ROOM-A1B2-C3D4", fontFamily = JetBrainsMonoFontFamily)
                                },
                                leadingIcon = { Icon(Icons.Default.Key, contentDescription = null) },
                                textStyle = MaterialTheme.typography.bodyLarge.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("lobby_join_room_key_input"),
                                shape = RoundedCornerShape(14.dp),
                            )

                            OutlinedTextField(
                                value = peerEndpointInput,
                                onValueChange = { peerEndpointInput = it },
                                label = { Text(stringResource(R.string.lobby_peer_endpoint_label)) },
                                placeholder = {
                                    Text("100.64.0.12:8000", fontFamily = JetBrainsMonoFontFamily)
                                },
                                leadingIcon = { Icon(Icons.Default.Router, contentDescription = null) },
                                textStyle = MaterialTheme.typography.bodyLarge.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                ),
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("lobby_join_peer_endpoint_input"),
                                shape = RoundedCornerShape(14.dp),
                            )

                            OutlinedButton(
                                onClick = { onJoinRoom(roomKeyInput, peerEndpointInput) },
                                enabled = !uiState.isBusy &&
                                    roomKeyInput.isNotBlank() &&
                                    peerEndpointInput.isNotBlank(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .testTag("lobby_join_room_button"),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, SignalCyan.copy(alpha = 0.7f)),
                            ) {
                                Text(stringResource(R.string.lobby_join_submit))
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }
}
