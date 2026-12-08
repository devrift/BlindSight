package com.example.ui

import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import com.example.data.model.AppState
import com.example.service.UpdateDownloadState
import com.example.ui.components.AllyFaceOrb
import com.example.ui.components.ConversationHistoryView
import com.example.ui.components.MemoryBankDialog
import com.example.ui.components.SettingsDialog
import com.example.ui.components.UpdateDialog
import com.example.ui.theme.AlertWarningRed
import com.example.ui.theme.DeepOceanicObsidian
import com.example.ui.theme.ElectricCobalt
import com.example.ui.theme.LiquidGlassBorder
import com.example.ui.theme.MidnightBlueGlass
import com.example.ui.theme.PorcelainCanvas
import com.example.ui.theme.PorcelainGlass
import com.example.ui.theme.SlateTextDark
import com.example.ui.theme.SlateTextMuted
import com.example.ui.theme.TextPrimaryWhite
import com.example.ui.theme.TextSecondarySlate
import com.example.ui.theme.VividCyan
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * BlindSight True Liquid Glass Accessibility Experience.
 *
 * Designed with authentic VisionOS multi-layer liquid depth, animated Ally Smiley face,
 * and unified Electric Cobalt / Royal Blue design system.
 */
@Composable
fun BlindSightScreen(
    viewModel: BlindSightViewModel
) {
    val uiState by viewModel.uiState.collectAsState()
    val telemetry by viewModel.telemetry.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val history by viewModel.history.collectAsState()
    val discoveredDevices by viewModel.discoveredDevices.collectAsState()

    var showSettingsDialogLocal by remember { mutableStateOf(false) }
    var showMemoryDialog by remember { mutableStateOf(false) }

    val coroutineScope = rememberCoroutineScope()

    val isDark = uiState.isDarkMode
    val canvasBg = if (isDark) DeepOceanicObsidian else PorcelainCanvas
    val glassBg = if (isDark) MidnightBlueGlass else PorcelainGlass
    val textPrimary = if (isDark) TextPrimaryWhite else SlateTextDark
    val textSecondary = if (isDark) TextSecondarySlate else SlateTextMuted

    val isGlassesConnected = uiState.isHardwareGlassesConnected || telemetry.isHardwareConnected

    val latestBitmap = remember(uiState.latestFrameBytes) {
        uiState.latestFrameBytes?.let { bytes ->
            try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            } catch (_: Exception) {
                null
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.detachCameraPreview()
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            // Global two-finger safety gesture: instantly silence speech anywhere
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val pressedPointers = event.changes.filter { it.pressed }
                        val downChanges = event.changes.filter { it.changedToDown() }
                        if (pressedPointers.size >= 2 || downChanges.size >= 2) {
                            event.changes.forEach { it.consume() }
                            viewModel.stopSpeaking()
                        }
                    }
                }
            },
        containerColor = canvasBg
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(canvasBg),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // =================================================================
            // 1. TOP HEADER: Connection Chip, Lens Switch, Status, Theme & Settings
            // =================================================================
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left: Functional Telemetry Chips (Glasses & Active Lens)
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Glasses Connection Chip
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(if (isGlassesConnected) ElectricCobalt.copy(alpha = 0.85f) else glassBg)
                            .border(1.dp, if (isGlassesConnected) VividCyan else LiquidGlassBorder, RoundedCornerShape(18.dp))
                            .clickable { viewModel.speakHardwareStatus() }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = if (isGlassesConnected) "Glasses connected." else "Glasses disconnected. Using phone camera fallback."
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (isGlassesConnected) VividCyan else Color(0xFF64748B))
                        )
                        Text(
                            text = if (isGlassesConnected) "Glasses Live" else "Glasses Off",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isGlassesConnected) Color.White else textSecondary,
                            maxLines = 1
                        )
                    }

                    // Active Sensor Lens Chip (Tap to Flip Front/Back Phone Camera)
                    val lensLabel = when {
                        isGlassesConnected -> "Glasses"
                        uiState.isFrontCamera -> "Front"
                        else -> "Back Cam"
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(glassBg)
                            .border(1.dp, LiquidGlassBorder, RoundedCornerShape(18.dp))
                            .clickable { viewModel.switchCamera() }
                            .padding(horizontal = 9.dp, vertical = 6.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = "Active lens: $lensLabel. Tap to flip camera."
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Cameraswitch,
                            contentDescription = null,
                            tint = ElectricCobalt,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = lensLabel,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = textSecondary,
                            maxLines = 1
                        )
                    }
                }

                // Right Actions: Mic Indicator Dot, Stop Speech, Spring Theme Switch, Isolated Settings Button
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val isListening = uiState.appState == AppState.COMMAND_LISTENING || uiState.appState == AppState.WAKE_LISTENING
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (isListening) VividCyan else Color(0xFF334155))
                    )

                    AnimatedVisibility(
                        visible = uiState.appState == AppState.SPEAKING,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        IconButton(
                            onClick = { viewModel.stopSpeaking() },
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(AlertWarningRed.copy(alpha = 0.2f))
                                .border(1.dp, AlertWarningRed, CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.StopCircle,
                                contentDescription = "Silence audio",
                                tint = AlertWarningRed,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    val thumbOffset by animateDpAsState(
                        targetValue = if (isDark) 18.dp else 0.dp,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessLow
                        ),
                        label = "topThemeSwitch"
                    )

                    Box(
                        modifier = Modifier
                            .width(46.dp)
                            .height(28.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (isDark) Color(0xFF0F2752) else Color(0xFFC7DEFF))
                            .border(1.dp, LiquidGlassBorder, RoundedCornerShape(14.dp))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { viewModel.toggleDarkMode() }
                            )
                            .padding(2.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Box(
                            modifier = Modifier
                                .offset(x = thumbOffset)
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(ElectricCobalt),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isDark) Icons.Default.DarkMode else Icons.Default.LightMode,
                                contentDescription = "Toggle Dark/Light theme",
                                tint = Color.White,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(glassBg)
                            .border(1.dp, LiquidGlassBorder, CircleShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { showSettingsDialogLocal = true }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Open Settings",
                            tint = textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // =================================================================
            // TEXT MEMORY FLOATING NOTIFICATION PILL
            // =================================================================
            val latestMessage = history.lastOrNull()
            AnimatedVisibility(
                visible = history.isNotEmpty(),
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 3.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (isDark) Color(0xCC0A1934) else Color(0xEEFFFFFF))
                        .border(1.dp, LiquidGlassBorder, RoundedCornerShape(16.dp))
                        .clickable { viewModel.setShowHistoryDialog(true) }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = "Text Memory: ${latestMessage?.text ?: ""}. Tap to view full speech transcript."
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Hearing,
                            contentDescription = null,
                            tint = ElectricCobalt,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (latestMessage != null) {
                                (if (latestMessage.isUser) "You: " else "BlindSight: ") + latestMessage.text
                            } else "Text Memory",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(ElectricCobalt.copy(alpha = 0.15f))
                            .border(1.dp, ElectricCobalt.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "${history.size} msgs",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = ElectricCobalt
                        )
                    }
                }
            }

            // =================================================================
            // 2. CENTER: LIVE CAMERA PREVIEW + COMPACT ALLY ORB (Zero Empty Space)
            // =================================================================
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.95f)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Live Camera Preview Viewport
                val previewBorderColor = if (uiState.isCameraScanning || isGlassesConnected) {
                    VividCyan
                } else {
                    LiquidGlassBorder
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color(0xFF071122))
                        .border(1.5.dp, previewBorderColor, RoundedCornerShape(24.dp))
                        .clickable { viewModel.describeScene() }
                        .semantics {
                            role = Role.Button
                            contentDescription = "Live camera preview. Tap to describe what is in front of you."
                        }
                ) {
                    when {
                        isGlassesConnected && latestBitmap != null -> {
                            Image(
                                bitmap = latestBitmap,
                                contentDescription = "Live smart glasses view",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        uiState.isPhoneCameraFallbackEnabled && uiState.hasCameraPermission -> {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    TextureView(ctx).apply {
                                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                            override fun onSurfaceTextureAvailable(
                                                surface: SurfaceTexture,
                                                width: Int,
                                                height: Int
                                            ) {
                                                viewModel.attachCameraPreview(this@apply, width, height)
                                            }

                                            override fun onSurfaceTextureSizeChanged(
                                                surface: SurfaceTexture,
                                                width: Int,
                                                height: Int
                                            ) {
                                                viewModel.updateCameraPreviewSize(this@apply, width, height)
                                            }

                                            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                                viewModel.detachCameraPreview(this@apply)
                                                return true
                                            }

                                            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
                                        }
                                    }
                                }
                            )
                        }
                        latestBitmap != null -> {
                            Image(
                                bitmap = latestBitmap,
                                contentDescription = "Last captured camera view",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        else -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Videocam,
                                    contentDescription = null,
                                    tint = VividCyan,
                                    modifier = Modifier.size(34.dp)
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = if (!uiState.isPhoneCameraFallbackEnabled) {
                                        "Phone Camera Off"
                                    } else {
                                        "Camera Preview Ready"
                                    },
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    textAlign = TextAlign.Center
                                )
                                Text(
                                    text = if (!uiState.isPhoneCameraFallbackEnabled) {
                                        "Enable in Settings"
                                    } else {
                                        "Allow camera permission"
                                    },
                                    fontSize = 11.sp,
                                    color = TextSecondarySlate,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }

                    // Top-left live source badge
                    val badgeText = when {
                        isGlassesConnected -> "GLASSES LIVE"
                        uiState.isFrontCamera -> "FRONT CAM"
                        uiState.hasCameraPermission && uiState.isPhoneCameraFallbackEnabled -> "BACK CAM LIVE"
                        else -> "CAM STANDBY"
                    }

                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xB3050C1A))
                            .border(1.dp, Color(0x5538BDF8), RoundedCornerShape(12.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isGlassesConnected || (uiState.hasCameraPermission && uiState.isPhoneCameraFallbackEnabled)) {
                                        Color(0xFF22C55E)
                                    } else {
                                        Color(0xFF94A3B8)
                                    }
                                )
                        )
                        Text(
                            text = badgeText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }

                    if (uiState.isCameraScanning) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(10.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(ElectricCobalt.copy(alpha = 0.9f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "SCANNING",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }

                    // Bottom crisp quick action bar inside camera viewport
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color(0xCC040914))
                                )
                            )
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(ElectricCobalt)
                                .clickable { viewModel.describeScene() }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Scan Scene",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                maxLines = 1
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xCC112240))
                                .border(1.dp, LiquidGlassBorder, RoundedCornerShape(12.dp))
                                .clickable { viewModel.readVisibleText() }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Read",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xCC112240))
                                .border(1.dp, LiquidGlassBorder, RoundedCornerShape(12.dp))
                                .clickable { viewModel.switchCamera() }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Flip",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = VividCyan,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Right Column: Compact Companion Orb + Live Radar Pill
                Column(
                    modifier = Modifier
                        .width(114.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(24.dp))
                        .background(glassBg)
                        .border(1.dp, LiquidGlassBorder, RoundedCornerShape(24.dp))
                        .clickable { viewModel.onTactileSingleTap() }
                        .padding(horizontal = 6.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    AllyFaceOrb(
                        appState = uiState.appState,
                        onClick = { viewModel.onTactileSingleTap() },
                        sizeDp = 96.dp,
                        isDarkMode = isDark,
                        modifier = Modifier
                            .semantics {
                                role = Role.Button
                                contentDescription = "BlindSight companion face. State: ${uiState.appState.label}. Tap to talk or resume."
                            }
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    val orbBadgeText = when (uiState.appState) {
                        AppState.STANDBY_PAUSED -> "Paused"
                        AppState.WAKE_LISTENING, AppState.COMMAND_LISTENING -> "Listening"
                        AppState.THINKING -> "Thinking"
                        AppState.SPEAKING -> "Speaking"
                        AppState.CONFIRMING -> "Ready"
                        AppState.CAUTION -> "Caution"
                        AppState.IDLE -> "Tap to Talk"
                    }

                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(ElectricCobalt.copy(alpha = 0.22f))
                            .border(1.dp, ElectricCobalt.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = null,
                            tint = VividCyan,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = orbBadgeText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = textPrimary,
                            maxLines = 1
                        )
                    }

                    if (isGlassesConnected) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Sensors,
                                contentDescription = null,
                                tint = VividCyan,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = "${telemetry.centerCm}cm",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = VividCyan
                            )
                        }
                    }
                }
            }

            // =================================================================
            // 3. BOTTOM TACTILE TOUCH GLASS SURFACE (Scrollable Clear Guidance)
            // =================================================================
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp))
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color(0x2EFFFFFF),
                                Color(0x05FFFFFF)
                            )
                        )
                    )
                    .background(glassBg)
                    .border(1.dp, LiquidGlassBorder, RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp))
                    .pointerInput(Unit) {
                        var lastTapTime = 0L
                        var tapCount = 0
                        var tapJob: Job? = null

                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                val downChanges = event.changes.filter { it.changedToDown() }
                                if (downChanges.size == 1 && event.changes.none { it.isConsumed }) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastTapTime < 380L) {
                                        tapCount++
                                    } else {
                                        tapCount = 1
                                    }
                                    lastTapTime = now

                                    tapJob?.cancel()
                                    tapJob = coroutineScope.launch {
                                        delay(320L)
                                        when (tapCount) {
                                            1 -> viewModel.onTactileSingleTap()
                                            2 -> viewModel.onTactileDoubleTap()
                                            3 -> viewModel.onTactileTripleTap()
                                            else -> viewModel.onTactileSingleTap()
                                        }
                                        tapCount = 0
                                    }
                                }
                            }
                        }
                    }
                    .padding(horizontal = 22.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                val stateHeadline = when (uiState.appState) {
                    AppState.STANDBY_PAUSED -> "Paused (Standby)"
                    AppState.IDLE -> "Tap Lower Glass to Talk"
                    AppState.WAKE_LISTENING, AppState.COMMAND_LISTENING -> "Listening to you..."
                    AppState.THINKING -> "Analyzing..."
                    AppState.SPEAKING -> "BlindSight Guiding..."
                    AppState.CONFIRMING -> "Understood"
                    AppState.CAUTION -> "Caution"
                }

                val headlineColor = when (uiState.appState) {
                    AppState.CAUTION -> AlertWarningRed
                    AppState.STANDBY_PAUSED -> Color(0xFF64748B)
                    AppState.WAKE_LISTENING, AppState.COMMAND_LISTENING -> VividCyan
                    AppState.CONFIRMING -> VividCyan
                    else -> textPrimary
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = stateHeadline,
                        fontSize = (23f * uiState.textSizeMultiplier).coerceIn(18f, 34f).sp,
                        fontWeight = FontWeight.Bold,
                        color = headlineColor,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    val primaryGuidanceText = if (uiState.statusText.isNotBlank()) {
                        uiState.statusText
                    } else {
                        "Directly ahead is clear. Proceed with confidence."
                    }

                    Text(
                        text = "\"$primaryGuidanceText\"",
                        fontSize = (18f * uiState.textSizeMultiplier).coerceIn(15f, 28f).sp,
                        fontWeight = FontWeight.Medium,
                        color = textPrimary,
                        lineHeight = (26f * uiState.textSizeMultiplier).coerceIn(22f, 38f).sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp)
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "Tap: Talk  |  2x Tap: Scan Scene  |  3x Tap: Read Text  |  2-Finger: Stop",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = textSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }

    // Modal Dialogs
    val isSettingsOpen = showSettingsDialogLocal || uiState.showSettingsDialog
    if (isSettingsOpen) {
        SettingsDialog(
            currentLanguage = uiState.language,
            onLanguageChange = { viewModel.setLanguage(it) },
            currentVoicePersona = uiState.voicePersona,
            onVoicePersonaChange = { viewModel.setVoicePersona(it) },
            currentTextSize = uiState.textSizeMultiplier,
            onTextSizeChange = { viewModel.setTextSize(it) },
            isDarkMode = uiState.isDarkMode,
            onToggleDarkMode = { viewModel.toggleDarkMode() },
            isPhoneCameraFallbackEnabled = uiState.isPhoneCameraFallbackEnabled,
            onTogglePhoneCameraFallback = { viewModel.togglePhoneCameraFallback() },
            currentGatewayUrl = uiState.gatewayUrl,
            onGatewayUrlChange = { viewModel.setGatewayUrl(it) },
            onAutoScanGlasses = { viewModel.autoScanGlasses() },
            discoveredDevices = discoveredDevices,
            onSelectDiscoveredDevice = { viewModel.connectToDiscoveredDevice(it) },
            singleTapAction = uiState.singleTapAction,
            onSingleTapActionChange = { viewModel.setSingleTapAction(it) },
            doubleTapAction = uiState.doubleTapAction,
            onDoubleTapActionChange = { viewModel.setDoubleTapAction(it) },
            tripleTapAction = uiState.tripleTapAction,
            onTripleTapActionChange = { viewModel.setTripleTapAction(it) },
            onCheckUpdates = { viewModel.checkForUpdates(silent = false) },
            onReadHelp = { viewModel.speakHardwareStatus() },
            onDismiss = {
                showSettingsDialogLocal = false
                viewModel.setShowSettingsDialog(false)
            }
        )
    }

    if (uiState.showHistoryDialog) {
        Dialog(onDismissRequest = { viewModel.setShowHistoryDialog(false) }) {
            Card(
                shape = RoundedCornerShape(28.dp),
                colors = CardDefaults.cardColors(containerColor = if (isDark) Color(0xFF060B14) else Color(0xFFEAF2FF)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .border(1.dp, LiquidGlassBorder, RoundedCornerShape(28.dp))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Conversation History",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = textPrimary
                        )
                        IconButton(onClick = { viewModel.setShowHistoryDialog(false) }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close history",
                                tint = textSecondary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    ConversationHistoryView(
                        messages = history,
                        onClearHistory = { viewModel.clearConversationHistory() },
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { viewModel.setShowHistoryDialog(false) },
                        colors = ButtonDefaults.buttonColors(containerColor = ElectricCobalt),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Close", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    if (showMemoryDialog) {
        val facts by viewModel.facts.collectAsState()
        MemoryBankDialog(
            facts = facts,
            onAddFact = { viewModel.addMemoryFact(it) },
            onForgetFact = { viewModel.removeMemoryFact(it) },
            onClearAll = { viewModel.clearAllMemories() },
            onDismiss = { showMemoryDialog = false }
        )
    }

    if (updateState !is UpdateDownloadState.Idle) {
        UpdateDialog(
            updateState = updateState,
            onStartDownload = { info ->
                viewModel.startUpdateDownload(info)
            },
            onOpenSettings = {
                viewModel.openInstallPermissionSettings()
            },
            onInstallNow = { apkFile ->
                viewModel.installDownloadedUpdate(apkFile)
            },
            onDismiss = { viewModel.dismissUpdateDialog() }
        )
    }
}
