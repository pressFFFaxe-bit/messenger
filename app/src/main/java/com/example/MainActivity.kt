package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.ui.MeshRoute
import com.example.ui.MeshViewModel
import com.example.ui.screens.ChatScreen
import com.example.ui.screens.NodeAuthScreen
import com.example.ui.screens.RoomLobbyScreen
import com.example.ui.screens.TailscaleSetupScreen
import com.example.ui.theme.MeshChatTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            MeshChatTheme {
                MeshChatApp()
            }
        }
    }
}

@Composable
private fun MeshChatApp(
    viewModel: MeshViewModel = viewModel(),
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val hostname by viewModel.hostnameInput.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        viewModel.startForegroundNodeService()
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                viewModel.startForegroundNodeService()
            } else {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            viewModel.startForegroundNodeService()
        }
    }

    LaunchedEffect(uiState.toastMessage) {
        val msg = uiState.toastMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.consumeToast()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = MeshRoute.Tailscale,
        ) {
            composable<MeshRoute.Tailscale> {
                TailscaleSetupScreen(
                    uiState = uiState,
                    hostname = hostname,
                    onHostnameChange = viewModel::updateHostname,
                    onStartInteractive = viewModel::connectTailscaleInteractive,
                    onConnectWithAuthKey = viewModel::connectTailscaleWithAuthKey,
                    onEnableLocalFallback = viewModel::enableLocalLanFallback,
                    onLogoutTailscale = viewModel::logoutTailscale,
                    onStartService = viewModel::startForegroundNodeService,
                    onCopyToast = viewModel::showToast,
                    onContinueToNext = {
                        val destination: MeshRoute = when {
                            uiState.currentUser == null -> MeshRoute.Auth
                            !uiState.roomKey.isNullOrBlank() -> MeshRoute.Chat
                            else -> MeshRoute.Lobby
                        }
                        navController.navigate(destination) {
                            launchSingleTop = true
                        }
                    },
                )
            }

            composable<MeshRoute.Auth> {
                NodeAuthScreen(
                    uiState = uiState,
                    onRegister = { login, password, deviceName, endpoint ->
                        viewModel.registerNode(login, password, deviceName, endpoint) { hasRoom ->
                            val target = if (hasRoom) MeshRoute.Chat else MeshRoute.Lobby
                            navController.navigate(target) {
                                popUpTo(MeshRoute.Auth) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    },
                    onLogin = { login, password, endpointOverride ->
                        viewModel.loginNode(login, password, endpointOverride) { hasRoom ->
                            val target = if (hasRoom) MeshRoute.Chat else MeshRoute.Lobby
                            navController.navigate(target) {
                                popUpTo(MeshRoute.Auth) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    },
                    onOpenTailscaleSettings = {
                        navController.navigate(MeshRoute.Tailscale) {
                            launchSingleTop = true
                        }
                    },
                )
            }

            composable<MeshRoute.Lobby> {
                RoomLobbyScreen(
                    uiState = uiState,
                    onCreateRoom = {
                        viewModel.createRoom {
                            navController.navigate(MeshRoute.Chat) {
                                launchSingleTop = true
                            }
                        }
                    },
                    onJoinRoom = { roomKey, peerEndpoint ->
                        viewModel.joinRoom(roomKey, peerEndpoint) {
                            navController.navigate(MeshRoute.Chat) {
                                launchSingleTop = true
                            }
                        }
                    },
                    onOpenExistingRoom = {
                        navController.navigate(MeshRoute.Chat) {
                            launchSingleTop = true
                        }
                    },
                    onOpenTailscaleSettings = {
                        navController.navigate(MeshRoute.Tailscale) {
                            launchSingleTop = true
                        }
                    },
                    onLogout = {
                        viewModel.logoutNode {
                            navController.navigate(MeshRoute.Auth) {
                                popUpTo(0) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    },
                    onCopyToast = viewModel::showToast,
                )
            }

            composable<MeshRoute.Chat> {
                ChatScreen(
                    uiState = uiState,
                    resolveThumbFile = viewModel::resolveThumbFile,
                    onSendMessage = viewModel::sendMessage,
                    onAttachImageUri = viewModel::attachImage,
                    onClearPendingImage = viewModel::clearPendingImage,
                    onDownloadOriginal = viewModel::downloadOriginal,
                    onClearChat = viewModel::clearChat,
                    onManualSync = viewModel::triggerManualSync,
                    onBackToLobby = {
                        navController.navigate(MeshRoute.Lobby) {
                            launchSingleTop = true
                        }
                    },
                    onOpenTailscaleSettings = {
                        navController.navigate(MeshRoute.Tailscale) {
                            launchSingleTop = true
                        }
                    },
                    onCopyToast = viewModel::showToast,
                )
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 16.dp),
        )
    }
}
