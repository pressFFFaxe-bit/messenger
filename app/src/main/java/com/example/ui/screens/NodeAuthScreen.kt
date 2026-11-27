package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.MeshUiState
import com.example.ui.components.ErrorBanner
import com.example.ui.components.MeshCard
import com.example.ui.components.ObsidianMeshBackground
import com.example.ui.components.StatusPill
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.SignalCyan

@Composable
fun NodeAuthScreen(
    uiState: MeshUiState,
    onRegister: (login: String, password: String, deviceName: String, endpoint: String) -> Unit,
    onLogin: (login: String, password: String, endpointOverride: String?) -> Unit,
    onOpenTailscaleSettings: () -> Unit,
) {
    var isRegisterMode by rememberSaveable { mutableStateOf(true) }
    var login by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var deviceName by rememberSaveable { mutableStateOf(uiState.defaultDeviceName) }
    var endpoint by rememberSaveable {
        mutableStateOf(uiState.tsnet.suggestedEndpoint ?: "127.0.0.1:8000")
    }

    LaunchedEffect(uiState.tsnet.tailscaleIp) {
        val tsIp = uiState.tsnet.tailscaleIp
        if (!tsIp.isNullOrBlank()) {
            endpoint = "$tsIp:8000"
        }
    }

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
                verticalArrangement = Arrangement.Center,
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 520.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                modifier = Modifier.size(46.dp),
                                shape = RoundedCornerShape(14.dp),
                                color = SignalCyan.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, SignalCyan.copy(alpha = 0.45f)),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Hub,
                                    contentDescription = "MeshChat",
                                    tint = SignalCyan,
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                            Column {
                                Text(
                                    text = stringResource(R.string.auth_title),
                                    style = MaterialTheme.typography.headlineMedium,
                                )
                                Text(
                                    text = "PBKDF2-HMAC-SHA256 • Протокол bridge.py",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        TextButton(
                            onClick = onOpenTailscaleSettings,
                            modifier = Modifier.testTag("auth_tailscale_settings_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Default.SettingsEthernet,
                                contentDescription = "Настройки Tailscale",
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("tsnet")
                        }
                    }

                    StatusPill(
                        label = if (!uiState.tsnet.tailscaleIp.isNullOrBlank()) {
                            "Tailscale IP: ${uiState.tsnet.tailscaleIp}:8000"
                        } else {
                            "Endpoint: ${uiState.tsnet.suggestedEndpoint ?: "127.0.0.1:8000"}"
                        },
                        active = uiState.tsnet.isReadyForMesh,
                        warning = !uiState.tsnet.isReadyForMesh,
                    )

                    MeshCard {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                SegmentedButton(
                                    selected = isRegisterMode,
                                    onClick = { isRegisterMode = true },
                                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                                    modifier = Modifier.testTag("auth_tab_register"),
                                ) {
                                    Text(stringResource(R.string.auth_tab_register))
                                }
                                SegmentedButton(
                                    selected = !isRegisterMode,
                                    onClick = { isRegisterMode = false },
                                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                                    modifier = Modifier.testTag("auth_tab_login"),
                                ) {
                                    Text(stringResource(R.string.auth_tab_login))
                                }
                            }

                            if (!uiState.errorMessage.isNullOrBlank()) {
                                ErrorBanner(message = uiState.errorMessage)
                            }

                            OutlinedTextField(
                                value = login,
                                onValueChange = { login = it },
                                label = { Text(stringResource(R.string.auth_login_label)) },
                                leadingIcon = { Icon(Icons.Default.Person, contentDescription = null) },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("auth_login_input"),
                                shape = RoundedCornerShape(14.dp),
                            )

                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text(stringResource(R.string.auth_password_label)) },
                                leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null) },
                                trailingIcon = {
                                    IconButton(
                                        onClick = { showPassword = !showPassword },
                                        modifier = Modifier.minimumInteractiveComponentSize(),
                                    ) {
                                        Icon(
                                            imageVector = if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = if (showPassword) "Скрыть пароль" else "Показать пароль",
                                        )
                                    }
                                },
                                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("auth_password_input"),
                                shape = RoundedCornerShape(14.dp),
                            )

                            if (isRegisterMode) {
                                OutlinedTextField(
                                    value = deviceName,
                                    onValueChange = { deviceName = it },
                                    label = { Text(stringResource(R.string.auth_device_name_label)) },
                                    leadingIcon = { Icon(Icons.Default.Devices, contentDescription = null) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("auth_device_name_input"),
                                    shape = RoundedCornerShape(14.dp),
                                )

                                OutlinedTextField(
                                    value = endpoint,
                                    onValueChange = { endpoint = it },
                                    label = { Text(stringResource(R.string.auth_endpoint_label)) },
                                    leadingIcon = { Icon(Icons.Default.Router, contentDescription = null) },
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                    ),
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("auth_endpoint_input"),
                                    shape = RoundedCornerShape(14.dp),
                                )
                            }

                            Spacer(modifier = Modifier.height(4.dp))

                            Button(
                                onClick = {
                                    if (isRegisterMode) {
                                        onRegister(login, password, deviceName, endpoint)
                                    } else {
                                        onLogin(login, password, uiState.tsnet.tailscaleIp?.let { "$it:8000" })
                                    }
                                },
                                enabled = !uiState.isBusy &&
                                    login.isNotBlank() &&
                                    password.isNotBlank() &&
                                    (!isRegisterMode || (deviceName.isNotBlank() && endpoint.isNotBlank())),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp)
                                    .testTag("auth_submit_button"),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                if (uiState.isBusy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                } else {
                                    Text(
                                        text = if (isRegisterMode) {
                                            stringResource(R.string.auth_register_submit)
                                        } else {
                                            stringResource(R.string.auth_login_submit)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
