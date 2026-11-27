package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.network.TsnetBackendState
import com.example.ui.MeshUiState
import com.example.ui.components.ErrorBanner
import com.example.ui.components.MeshCard
import com.example.ui.components.MonospaceCopyBox
import com.example.ui.components.ObsidianMeshBackground
import com.example.ui.components.StatusPill
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.MeshAmber
import com.example.ui.theme.MeshEmerald
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurfaceHigh
import com.example.ui.theme.SignalCyan

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TailscaleSetupScreen(
    uiState: MeshUiState,
    hostname: String,
    onHostnameChange: (String) -> Unit,
    onStartInteractive: (String) -> Unit,
    onConnectWithAuthKey: (String, String) -> Unit,
    onEnableLocalFallback: () -> Unit,
    onLogoutTailscale: () -> Unit,
    onStartService: () -> Unit,
    onCopyToast: (String) -> Unit,
    onContinueToNext: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var authKey by rememberSaveable { mutableStateOf("") }
    var showKey by rememberSaveable { mutableStateOf(false) }

    val ts = uiState.tsnet
    val isStarting = ts.backendState == TsnetBackendState.Starting
    val isRunning = ts.backendState == TsnetBackendState.Running
    val isLocalMode = ts.backendState == TsnetBackendState.LocalFallback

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
                    .padding(horizontal = 16.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 600.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // Header Brand
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Surface(
                            modifier = Modifier.size(52.dp),
                            shape = RoundedCornerShape(16.dp),
                            color = SignalCyan.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, SignalCyan.copy(alpha = 0.45f)),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Hub,
                                contentDescription = "MeshChat",
                                tint = SignalCyan,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.tailscale_title),
                                style = MaterialTheme.typography.headlineMedium,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                            Text(
                                text = stringResource(R.string.tailscale_subtitle),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // Telemetry Status Card
                    MeshCard {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Статус узла & транспорта",
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                StatusPill(
                                    label = when (ts.backendState) {
                                        TsnetBackendState.Running -> "tsnet Online"
                                        TsnetBackendState.NeedsLogin -> "Ждёт вход"
                                        TsnetBackendState.Starting -> "Запуск..."
                                        TsnetBackendState.LocalFallback -> "LAN / Local"
                                        TsnetBackendState.Error -> "Ошибка"
                                        TsnetBackendState.Stopped -> "Остановлен"
                                    },
                                    active = isRunning || isLocalMode,
                                    warning = isStarting || ts.backendState == TsnetBackendState.NeedsLogin,
                                )
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                StatusPill(
                                    label = "Без Android VpnService",
                                    active = true,
                                )
                                StatusPill(
                                    label = if (uiState.server.running) "Ktor CIO :${uiState.server.port}" else "Ktor CIO off",
                                    active = uiState.server.running,
                                )
                                StatusPill(
                                    label = if (uiState.wakeLockHeld) "WakeLock + FGS" else "FGS не запущен",
                                    active = uiState.foregroundServiceRunning,
                                    warning = !uiState.foregroundServiceRunning,
                                )
                                if (ts.isUsingTsnetDialer) {
                                    StatusPill(
                                        label = "tsnet dialer :${ts.httpProxyPort}",
                                        active = true,
                                    )
                                }
                            }

                            Text(
                                text = ts.statusDetail,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            if (!ts.tailscaleIp.isNullOrBlank()) {
                                MonospaceCopyBox(
                                    label = "Виртуальный Tailscale Endpoint",
                                    value = "${ts.tailscaleIp}:8000",
                                    onCopy = {
                                        clipboard.setText(AnnotatedString("${ts.tailscaleIp}:8000"))
                                        onCopyToast("Endpoint ${ts.tailscaleIp}:8000 скопирован")
                                    },
                                    testTag = "copy_tailscale_ip_box",
                                )
                            } else if (!ts.suggestedEndpoint.isNullOrBlank()) {
                                MonospaceCopyBox(
                                    label = "Доступный Endpoint",
                                    value = ts.suggestedEndpoint ?: "127.0.0.1:8000",
                                    onCopy = {
                                        val ep = ts.suggestedEndpoint ?: "127.0.0.1:8000"
                                        clipboard.setText(AnnotatedString(ep))
                                        onCopyToast("Endpoint $ep скопирован")
                                    },
                                    testTag = "copy_suggested_endpoint_box",
                                )
                            }

                            if (!ts.nativeAarBundled) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MeshAmber.copy(alpha = 0.10f),
                                    border = BorderStroke(1.dp, MeshAmber.copy(alpha = 0.35f)),
                                ) {
                                    Text(
                                        text = "В этой превью-сборке отсутствует скомпилированный libtailscale.aar. GitHub Actions (.github/workflows/build-apk.yml) автоматически собирает tsnet-bridge в app/libs/libtailscale.aar перед сборкой APK. Сейчас доступен полный LAN/Local режим с Ktor CIO :8000.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            }
                        }
                    }

                    val combinedError = uiState.errorMessage ?: ts.errorMessage
                    if (!combinedError.isNullOrBlank()) {
                        ErrorBanner(message = combinedError)
                    }

                    // Tailscale Login Card (Browser Auth URL + Auth Key)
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
                                    imageVector = Icons.Default.Shield,
                                    contentDescription = null,
                                    tint = SignalCyan,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = "Вход в Tailscale (filesDir/tsnet)",
                                    style = MaterialTheme.typography.titleLarge,
                                )
                            }

                            OutlinedTextField(
                                value = hostname,
                                onValueChange = onHostnameChange,
                                label = { Text(stringResource(R.string.tailscale_hostname_label)) },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("tailscale_hostname_input"),
                                shape = RoundedCornerShape(14.dp),
                            )

                            // Interactive Browser Login
                            val authUrl = ts.authUrl
                            if (!authUrl.isNullOrBlank()) {
                                Button(
                                    onClick = {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))
                                        context.startActivity(intent)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(52.dp)
                                        .testTag("tailscale_open_auth_url_button"),
                                    shape = RoundedCornerShape(14.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(stringResource(R.string.tailscale_open_browser))
                                }

                                MonospaceCopyBox(
                                    label = "Ссылка авторизации Tailscale",
                                    value = authUrl,
                                    onCopy = {
                                        clipboard.setText(AnnotatedString(authUrl))
                                        onCopyToast("Ссылка авторизации скопирована")
                                    },
                                    testTag = "tailscale_copy_auth_url",
                                )
                            } else {
                                Button(
                                    onClick = { onStartInteractive(hostname) },
                                    enabled = !isStarting,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(52.dp)
                                        .testTag("tailscale_start_browser_auth_button"),
                                    shape = RoundedCornerShape(14.dp),
                                ) {
                                    if (isStarting) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.onPrimary,
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                    } else {
                                        Icon(
                                            imageVector = Icons.Default.Language,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                    }
                                    Text(stringResource(R.string.tailscale_start_interactive))
                                }
                            }

                            HorizontalDivider(color = ObsidianBorder)

                            // Auth Key quick login
                            Text(
                                text = stringResource(R.string.tailscale_auth_key_label),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )

                            OutlinedTextField(
                                value = authKey,
                                onValueChange = { authKey = it },
                                placeholder = {
                                    Text(
                                        text = stringResource(R.string.tailscale_auth_key_hint),
                                        fontFamily = JetBrainsMonoFontFamily,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Key,
                                        contentDescription = null,
                                        tint = SignalCyan,
                                    )
                                },
                                trailingIcon = {
                                    IconButton(
                                        onClick = { showKey = !showKey },
                                        modifier = Modifier.minimumInteractiveComponentSize(),
                                    ) {
                                        Icon(
                                            imageVector = if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = if (showKey) "Скрыть ключ" else "Показать ключ",
                                        )
                                    }
                                },
                                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("tailscale_auth_key_input"),
                                shape = RoundedCornerShape(14.dp),
                            )

                            OutlinedButton(
                                onClick = { onConnectWithAuthKey(hostname, authKey) },
                                enabled = !isStarting && authKey.isNotBlank(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                                    .testTag("tailscale_connect_key_button"),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, SignalCyan.copy(alpha = 0.6f)),
                            ) {
                                Text(stringResource(R.string.tailscale_connect_key))
                            }

                            if (isRunning) {
                                TextButton(
                                    onClick = onLogoutTailscale,
                                    modifier = Modifier
                                        .align(Alignment.End)
                                        .testTag("tailscale_logout_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.PowerSettingsNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Отключить узел Tailscale")
                                }
                            }
                        }
                    }

                    // Background Service & One UI Battery Settings Card
                    MeshCard {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.BatteryChargingFull,
                                        contentDescription = null,
                                        tint = MeshEmerald,
                                    )
                                    Text(
                                        text = "Фоновая служба (One UI / WakeLock)",
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                }
                            }
                            Text(
                                text = "Foreground Service удерживает PARTIAL_WAKE_LOCK, сервер Ktor CIO (:8000) и WebSocket при выключенном экране.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                OutlinedButton(
                                    onClick = onStartService,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("start_fgs_button"),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(if (uiState.foregroundServiceRunning) "Служба активна" else "Запустить FGS")
                                }
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("battery_settings_button"),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text("Батарея Android")
                                }
                            }
                        }
                    }

                    // Primary Continue CTA
                    if (isRunning || isLocalMode) {
                        Button(
                            onClick = onContinueToNext,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .testTag("tailscale_continue_button"),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MeshEmerald,
                                contentColor = Color(0xFF041C10),
                            ),
                        ) {
                            Text(
                                text = if (uiState.currentUser != null) "Вернуться в MeshChat" else stringResource(R.string.tailscale_continue_node),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = null,
                            )
                        }
                    } else {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = ObsidianSurfaceHigh,
                            border = BorderStroke(1.dp, ObsidianBorder),
                        ) {
                            TextButton(
                                onClick = {
                                    onEnableLocalFallback()
                                    onContinueToNext()
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .testTag("tailscale_local_continue_button"),
                            ) {
                                Text(
                                    text = stringResource(R.string.tailscale_continue_local),
                                    color = SignalCyan,
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = null,
                                    tint = SignalCyan,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }
}
