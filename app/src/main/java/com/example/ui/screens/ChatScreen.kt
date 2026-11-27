package com.example.ui.screens

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.example.R
import com.example.data.MeshMessage
import com.example.data.PeerStatusEntry
import com.example.ui.MeshUiState
import com.example.ui.PreparedImageAttachment
import com.example.ui.components.ObsidianMeshBackground
import com.example.ui.theme.BubblePeer
import com.example.ui.theme.BubblePeerBorder
import com.example.ui.theme.BubbleSelf
import com.example.ui.theme.BubbleSelfBorder
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.MeshDanger
import com.example.ui.theme.MeshEmerald
import com.example.ui.theme.ObsidianBackground
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceHigh
import com.example.ui.theme.SignalCyan
import com.example.ui.theme.TextMuted
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun ChatScreen(
    uiState: MeshUiState,
    resolveThumbFile: (String?) -> File?,
    onSendMessage: (String) -> Unit,
    onAttachImageUri: (android.net.Uri) -> Unit,
    onClearPendingImage: () -> Unit,
    onDownloadOriginal: (MeshMessage, (File?) -> Unit) -> Unit,
    onClearChat: () -> Unit,
    onManualSync: () -> Unit,
    onBackToLobby: () -> Unit,
    onOpenTailscaleSettings: () -> Unit,
    onCopyToast: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var draftText by rememberSaveable { mutableStateOf("") }
    var showClearDialog by remember { mutableStateOf(false) }
    var lightboxMessage by remember { mutableStateOf<MeshMessage?>(null) }
    var lightboxFile by remember { mutableStateOf<File?>(null) }

    val listState = rememberLazyListState()

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            onAttachImageUri(uri)
        }
    }

    LaunchedEffect(uiState.messages.size) {
        if (uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.lastIndex)
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { _ ->
        ObsidianMeshBackground {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 860.dp),
                ) {
                    // Header + Peers Strip
                    ChatHeader(
                        roomKey = uiState.roomKey ?: "ROOM-????-????",
                        peers = uiState.peers,
                        onCopyRoomKey = {
                            val key = uiState.roomKey
                            if (!key.isNullOrBlank()) {
                                clipboard.setText(AnnotatedString(key))
                                onCopyToast("Room Key $key скопирован")
                            }
                        },
                        onBack = onBackToLobby,
                        onSync = onManualSync,
                        onOpenTailscale = onOpenTailscaleSettings,
                        onRequestClear = { showClearDialog = true },
                    )

                    // Messages Feed
                    if (uiState.messages.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Surface(
                                    modifier = Modifier.size(60.dp),
                                    shape = RoundedCornerShape(18.dp),
                                    color = SignalCyan.copy(alpha = 0.12f),
                                    border = BorderStroke(1.dp, SignalCyan.copy(alpha = 0.35f)),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Forum,
                                        contentDescription = null,
                                        tint = SignalCyan,
                                        modifier = Modifier.padding(16.dp),
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.chat_empty_title),
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                Text(
                                    text = stringResource(R.string.chat_empty_subtitle),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .testTag("chat_messages_list"),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(uiState.messages, key = { it.uuid }) { msg ->
                                val isSelf = uiState.currentUser != null &&
                                    msg.senderEndpoint == uiState.currentUser.endpoint
                                MessageBubble(
                                    message = msg,
                                    isSelf = isSelf,
                                    thumbFile = resolveThumbFile(msg.thumbFile),
                                    onCopyText = {
                                        clipboard.setText(AnnotatedString(msg.content))
                                        onCopyToast("Текст скопирован")
                                    },
                                    onOpenImage = { file ->
                                        lightboxMessage = msg
                                        lightboxFile = file
                                    },
                                    onDownloadOriginal = {
                                        onDownloadOriginal(msg) { downloaded ->
                                            if (downloaded != null) {
                                                lightboxMessage = msg
                                                lightboxFile = downloaded
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }

                    // Attachment Preview Bar
                    uiState.pendingImage?.let { attachment ->
                        PendingAttachmentBar(
                            attachment = attachment,
                            onCancel = onClearPendingImage,
                        )
                    }

                    // Composer
                    ChatComposer(
                        draftText = draftText,
                        hasAttachment = uiState.pendingImage != null,
                        onDraftChange = { draftText = it },
                        onPickPhoto = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onSend = {
                            val toSend = draftText
                            draftText = ""
                            onSendMessage(toSend)
                        },
                    )
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            containerColor = ObsidianSurface,
            title = { Text(stringResource(R.string.chat_clear_confirm_title)) },
            text = { Text(stringResource(R.string.chat_clear_confirm_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        showClearDialog = false
                        onClearChat()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MeshDanger),
                    modifier = Modifier.testTag("confirm_clear_chat_button"),
                ) {
                    Text(stringResource(R.string.chat_clear_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(stringResource(R.string.chat_cancel_action))
                }
            },
        )
    }

    val activeLightboxMsg = lightboxMessage
    val activeLightboxFile = lightboxFile
    if (activeLightboxMsg != null && activeLightboxFile != null) {
        ImageLightboxDialog(
            imageFile = activeLightboxFile,
            caption = activeLightboxMsg.content,
            hasOriginal = !activeLightboxMsg.originalFile.isNullOrBlank(),
            onDownloadOriginal = {
                onDownloadOriginal(activeLightboxMsg) { downloaded ->
                    if (downloaded != null) {
                        lightboxFile = downloaded
                    }
                }
            },
            onDismiss = {
                lightboxMessage = null
                lightboxFile = null
            },
        )
    }
}

@Composable
private fun ChatHeader(
    roomKey: String,
    peers: List<PeerStatusEntry>,
    onCopyRoomKey: () -> Unit,
    onBack: () -> Unit,
    onSync: () -> Unit,
    onOpenTailscale: () -> Unit,
    onRequestClear: () -> Unit,
) {
    Surface(
        color = ObsidianSurface,
        border = BorderStroke(0.dp, Color.Transparent),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_back_to_lobby_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Назад в лобби",
                        )
                    }

                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onCopyRoomKey)
                            .testTag("chat_copy_room_key_pill"),
                        shape = RoundedCornerShape(10.dp),
                        color = ObsidianBackground,
                        border = BorderStroke(1.dp, ObsidianBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = roomKey,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = SignalCyan,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = "Копировать Room Key",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onSync,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_sync_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Sync,
                            contentDescription = "Синхронизировать с пирами",
                            tint = SignalCyan,
                        )
                    }
                    IconButton(
                        onClick = onOpenTailscale,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_tailscale_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.SettingsEthernet,
                            contentDescription = "Статус Tailscale",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = onRequestClear,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_clear_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteSweep,
                            contentDescription = "Очистить чат",
                            tint = MeshDanger,
                        )
                    }
                }
            }

            if (peers.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(peers, key = { it.deviceKey }) { peer ->
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = ObsidianSurfaceHigh,
                            border = BorderStroke(
                                1.dp,
                                if (peer.online || peer.isSelf) MeshEmerald.copy(alpha = 0.4f) else ObsidianBorder,
                            ),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(if (peer.online || peer.isSelf) MeshEmerald else TextMuted),
                                )
                                Text(
                                    text = if (peer.isSelf) "${peer.deviceName} (Вы)" else peer.deviceName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = ObsidianBorder)
        }
    }
}

@Composable
private fun MessageBubble(
    message: MeshMessage,
    isSelf: Boolean,
    thumbFile: File?,
    onCopyText: () -> Unit,
    onOpenImage: (File) -> Unit,
    onDownloadOriginal: () -> Unit,
) {
    val alignment = if (isSelf) Alignment.End else Alignment.Start
    val bubbleColor = if (isSelf) BubbleSelf else BubblePeer
    val borderColor = if (isSelf) BubbleSelfBorder else BubblePeerBorder
    val bubbleShape = RoundedCornerShape(
        topStart = 16.dp,
        topEnd = 16.dp,
        bottomStart = if (isSelf) 16.dp else 4.dp,
        bottomEnd = if (isSelf) 4.dp else 16.dp,
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = alignment,
    ) {
        Surface(
            modifier = Modifier.widthIn(min = 120.dp, max = 320.dp),
            shape = bubbleShape,
            color = bubbleColor,
            border = BorderStroke(1.dp, borderColor),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = message.senderName,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isSelf) Color(0xFF93C5FD) else SignalCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = formatLocalTime(message.timestampUtc),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (message.type == "image") {
                    if (thumbFile != null && thumbFile.isFile) {
                        AsyncImage(
                            model = thumbFile,
                            contentDescription = message.content.ifBlank { "Фото" },
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 140.dp, max = 260.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onOpenImage(thumbFile) },
                        )
                    } else {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(100.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = ObsidianBackground,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "Синхронизация превью...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    if (message.content.isNotBlank()) {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }

                    if (!message.originalFile.isNullOrBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = onDownloadOriginal,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.chat_download_original),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = message.content,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = onCopyText,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.chat_copy),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingAttachmentBar(
    attachment: PreparedImageAttachment,
    onCancel: () -> Unit,
) {
    val previewBitmap = remember(attachment.thumbBytes) {
        BitmapFactory.decodeByteArray(attachment.thumbBytes, 0, attachment.thumbBytes.size)
            ?.asImageBitmap()
    }
    Surface(
        color = ObsidianSurfaceHigh,
        border = BorderStroke(1.dp, ObsidianBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (previewBitmap != null) {
                    Image(
                        bitmap = previewBitmap,
                        contentDescription = "Предпросмотр фото",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                }
                Column {
                    Text(
                        text = attachment.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "Превью ${(attachment.thumbBytes.size / 1024).coerceAtLeast(1)} КБ",
                        style = MaterialTheme.typography.labelSmall,
                        color = SignalCyan,
                    )
                }
            }
            IconButton(
                onClick = onCancel,
                modifier = Modifier.minimumInteractiveComponentSize(),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Убрать вложение",
                )
            }
        }
    }
}

@Composable
private fun ChatComposer(
    draftText: String,
    hasAttachment: Boolean,
    onDraftChange: (String) -> Unit,
    onPickPhoto: () -> Unit,
    onSend: () -> Unit,
) {
    val canSend = draftText.isNotBlank() || hasAttachment
    Surface(
        color = ObsidianSurface,
    ) {
        Column {
            HorizontalDivider(color = ObsidianBorder)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = ObsidianSurfaceHigh,
                    border = BorderStroke(1.dp, ObsidianBorder),
                ) {
                    IconButton(
                        onClick = onPickPhoto,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("chat_pick_photo_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.PhotoLibrary,
                            contentDescription = "Выбрать фото",
                            tint = SignalCyan,
                        )
                    }
                }

                OutlinedTextField(
                    value = draftText,
                    onValueChange = onDraftChange,
                    placeholder = { Text(stringResource(R.string.chat_input_hint)) },
                    maxLines = 4,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("chat_message_input"),
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = ObsidianBackground,
                        unfocusedContainerColor = ObsidianBackground,
                        focusedBorderColor = SignalCyan,
                        unfocusedBorderColor = ObsidianBorder,
                    ),
                )

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (canSend) SignalCyan else ObsidianSurfaceHigh,
                ) {
                    IconButton(
                        onClick = onSend,
                        enabled = canSend,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("chat_send_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Отправить",
                            tint = if (canSend) Color(0xFF041C2A) else TextMuted,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageLightboxDialog(
    imageFile: File,
    caption: String,
    hasOriginal: Boolean,
    onDownloadOriginal: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.94f))
                .clickable(onClick = onDismiss)
                .padding(16.dp),
        ) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                AsyncImage(
                    model = imageFile,
                    contentDescription = caption.ifBlank { "Просмотр фото" },
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .clip(RoundedCornerShape(12.dp)),
                )
                if (caption.isNotBlank()) {
                    Text(
                        text = caption,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (hasOriginal) {
                        Button(onClick = onDownloadOriginal) {
                            Icon(Icons.Default.Download, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.chat_download_original))
                        }
                    }
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.chat_close), color = Color.White)
                    }
                }
            }
        }
    }
}

private val localTimeFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

private fun formatLocalTime(isoUtc: String): String {
    return try {
        localTimeFormatter.format(Instant.parse(isoUtc))
    } catch (_: Exception) {
        ""
    }
}
