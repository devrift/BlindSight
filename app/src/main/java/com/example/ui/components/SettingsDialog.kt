package com.example.ui.components

import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebViewClient
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.model.NearbyDiscoveredDevice
import com.example.data.model.SupportedLanguage
import com.example.data.model.TactileAction
import com.example.service.VoicePersona
import com.example.ui.theme.ElectricCobalt
import com.example.ui.theme.LiquidGlassBorder
import com.example.ui.theme.MidnightBlueGlass
import com.example.ui.theme.PorcelainGlass
import com.example.ui.theme.SlateTextDark
import com.example.ui.theme.SlateTextMuted
import com.example.ui.theme.TextPrimaryWhite
import com.example.ui.theme.TextSecondarySlate
import com.example.ui.theme.VividCyan

/**
 * Modern Liquid Glass Settings Dialog.
 * Clean, accessible settings with elegant dropdown gesture customization.
 */
@Composable
fun SettingsDialog(
    currentLanguage: SupportedLanguage,
    onLanguageChange: (SupportedLanguage) -> Unit,
    currentVoicePersona: VoicePersona = VoicePersona.AUTO,
    onVoicePersonaChange: (VoicePersona) -> Unit = {},
    currentTextSize: Float,
    onTextSizeChange: (Float) -> Unit,
    isDarkMode: Boolean = true,
    onToggleDarkMode: () -> Unit = {},
    isPhoneCameraFallbackEnabled: Boolean = true,
    onTogglePhoneCameraFallback: () -> Unit = {},
    currentGatewayUrl: String = "",
    onGatewayUrlChange: (String) -> Unit = {},
    gatewayTokenConfigured: Boolean = false,
    onGatewayTokenChange: (String) -> Unit = {},
    onAutoScanGlasses: () -> Unit = {},
    discoveredDevices: List<NearbyDiscoveredDevice> = emptyList(),
    onSelectDiscoveredDevice: (NearbyDiscoveredDevice) -> Unit = {},
    singleTapAction: TactileAction = TactileAction.START_LISTENING,
    onSingleTapActionChange: (TactileAction) -> Unit = {},
    doubleTapAction: TactileAction = TactileAction.DESCRIBE_SCENE,
    onDoubleTapActionChange: (TactileAction) -> Unit = {},
    tripleTapAction: TactileAction = TactileAction.READ_TEXT,
    onTripleTapActionChange: (TactileAction) -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onReadHelp: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val dialogBg = if (isDarkMode) MidnightBlueGlass else PorcelainGlass
    val textPrimary = if (isDarkMode) TextPrimaryWhite else SlateTextDark
    val textSecondary = if (isDarkMode) TextSecondarySlate else SlateTextMuted
    val cardSurface = if (isDarkMode) Color(0xFF060B14) else Color(0xFFF1F6FF)

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(dialogBg)
                .border(1.dp, LiquidGlassBorder, RoundedCornerShape(28.dp))
                .padding(20.dp)
                .verticalScroll(rememberScrollState())
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = null,
                        tint = ElectricCobalt,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = "Settings",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = textPrimary
                    )
                }

                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.semantics {
                        role = Role.Button
                        contentDescription = "Close settings dialog."
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = textSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Theme Switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cardSurface)
                    .border(1.dp, LiquidGlassBorder, RoundedCornerShape(14.dp))
                    .padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isDarkMode) "Deep Oceanic Obsidian" else "Porcelain Ice Light",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = textPrimary
                    )
                    Text(
                        text = if (isDarkMode) "Electric blue and midnight glass" else "Clean porcelain glass with cerulean accents",
                        fontSize = 12.sp,
                        color = textSecondary
                    )
                }

                val thumbOffset by animateDpAsState(
                    targetValue = if (isDarkMode) 24.dp else 0.dp,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessLow
                    ),
                    label = "themeSwitchThumb"
                )

                Box(
                    modifier = Modifier
                        .width(54.dp)
                        .height(30.dp)
                        .clip(RoundedCornerShape(15.dp))
                        .background(if (isDarkMode) Color(0xFF0F2752) else Color(0xFFC7DEFF))
                        .border(1.dp, LiquidGlassBorder, RoundedCornerShape(15.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onToggleDarkMode
                        )
                        .padding(3.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Box(
                        modifier = Modifier
                            .offset(x = thumbOffset)
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(
                                    listOf(ElectricCobalt, VividCyan)
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isDarkMode) Icons.Default.DarkMode else Icons.Default.LightMode,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // =================================================================
            // TACTILE GESTURES DROPDOWNS
            // =================================================================
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Gesture,
                    contentDescription = null,
                    tint = ElectricCobalt,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Screen Gestures",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = textPrimary
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Select what each touch gesture on the screen does:",
                fontSize = 12.sp,
                color = textSecondary
            )
            Spacer(modifier = Modifier.height(10.dp))

            // Single Tap Dropdown
            TactileGestureDropdown(
                gestureLabel = "Single Tap",
                selectedAction = singleTapAction,
                onSelectAction = onSingleTapActionChange,
                cardSurface = cardSurface,
                textPrimary = textPrimary,
                textSecondary = textSecondary
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Double Tap Dropdown
            TactileGestureDropdown(
                gestureLabel = "Double Tap",
                selectedAction = doubleTapAction,
                onSelectAction = onDoubleTapActionChange,
                cardSurface = cardSurface,
                textPrimary = textPrimary,
                textSecondary = textSecondary
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Triple Tap Dropdown
            TactileGestureDropdown(
                gestureLabel = "Triple Tap",
                selectedAction = tripleTapAction,
                onSelectAction = onTripleTapActionChange,
                cardSurface = cardSurface,
                textPrimary = textPrimary,
                textSecondary = textSecondary
            )

            Spacer(modifier = Modifier.height(16.dp))

            // =================================================================
            // TAP-ONLY VOICE ACTIVATION CARD
            // =================================================================
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cardSurface)
                    .border(1.dp, LiquidGlassBorder, RoundedCornerShape(14.dp))
                    .padding(14.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = null,
                        tint = VividCyan,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Voice Activation",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = textPrimary
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Tap the center button once, then speak. There is no always-on wake phrase.",
                    fontSize = 12.sp,
                    color = textSecondary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(ElectricCobalt.copy(alpha = 0.2f))
                            .border(1.dp, ElectricCobalt.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                            .padding(vertical = 6.dp, horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No wake word",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = VividCyan
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(ElectricCobalt.copy(alpha = 0.2f))
                            .border(1.dp, ElectricCobalt.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                            .padding(vertical = 6.dp, horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Tap to speak",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = VividCyan
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Text Size
            Text(
                text = "Text Size",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = textPrimary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val sizes = listOf(1.0f to "A Normal", 1.2f to "A+ Large", 1.45f to "A++ Extra")
                sizes.forEach { (scale, label) ->
                    val isSelected = currentTextSize == scale
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) ElectricCobalt else cardSurface)
                            .border(1.dp, if (isSelected) VividCyan else LiquidGlassBorder, RoundedCornerShape(12.dp))
                            .clickable { onTextSizeChange(scale) }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isSelected) Color.White else textPrimary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Mobile Back Camera Fallback
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cardSurface)
                    .border(1.dp, LiquidGlassBorder, RoundedCornerShape(14.dp))
                    .padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Mobile Camera Fallback",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = textPrimary
                    )
                    Text(
                        text = "Inspect path ahead using phone camera when smart glasses are disconnected.",
                        fontSize = 12.sp,
                        color = textSecondary
                    )
                }

                Switch(
                    checked = isPhoneCameraFallbackEnabled,
                    onCheckedChange = { onTogglePhoneCameraFallback() },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = VividCyan,
                        checkedTrackColor = ElectricCobalt.copy(alpha = 0.5f)
                    )
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // =================================================================
            // SMART GLASSES HARDWARE SETUP (blindsight-setup)
            // =================================================================
            var showEspWifiPortal by remember { mutableStateOf(false) }

            if (showEspWifiPortal) {
                EspWifiPortalDialog(onDismiss = { showEspWifiPortal = false })
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cardSurface)
                    .border(1.dp, LiquidGlassBorder, RoundedCornerShape(14.dp))
                    .padding(14.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Sensors,
                        contentDescription = null,
                        tint = ElectricCobalt,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "BlindSight Hardware (blindsight-setup)",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = textPrimary
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Direct connection to smart glasses on blindsight-setup (192.168.4.1) or hotspot.",
                    fontSize = 12.sp,
                    color = textSecondary
                )

                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Pi gateway for AI answers",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = textPrimary
                )
                Text(
                    text = "The gateway holds the model key, so the phone does not. Only fill in a token if the Pi has BLINDSIGHT_API_TOKEN set; then both must match.",
                    fontSize = 11.sp,
                    color = textSecondary.copy(alpha = 0.85f),
                    lineHeight = 15.sp
                )
                Spacer(modifier = Modifier.height(6.dp))

                var gatewayUrlInput by remember(currentGatewayUrl) {
                    mutableStateOf(currentGatewayUrl)
                }
                OutlinedTextField(
                    value = gatewayUrlInput,
                    onValueChange = { gatewayUrlInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Gateway address") },
                    placeholder = { Text("http://192.168.4.1:5000") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = textPrimary,
                        unfocusedTextColor = textPrimary,
                        focusedBorderColor = ElectricCobalt,
                        unfocusedBorderColor = LiquidGlassBorder,
                        focusedLabelColor = textSecondary,
                        unfocusedLabelColor = textSecondary,
                        cursorColor = ElectricCobalt
                    )
                )

                Spacer(modifier = Modifier.height(8.dp))
                var gatewayTokenInput by remember { mutableStateOf("") }
                var showGatewayToken by remember { mutableStateOf(false) }
                OutlinedTextField(
                    value = gatewayTokenInput,
                    onValueChange = { gatewayTokenInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = {
                        Text(
                            if (gatewayTokenConfigured) "Gateway token (a token is saved)"
                            else "Gateway token (optional)"
                        )
                    },
                    placeholder = {
                        Text(
                            if (gatewayTokenConfigured) "leave blank to keep the saved token"
                            else "paste the token from edge_server/.env"
                        )
                    },
                    // Masked by default: this is a credential, and the settings
                    // screen is exactly where someone might be screen-sharing.
                    // The show toggle exists so a blind user can verify what was
                    // typed instead of having to trust bullets.
                    visualTransformation = if (showGatewayToken) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = textPrimary,
                        unfocusedTextColor = textPrimary,
                        focusedBorderColor = ElectricCobalt,
                        unfocusedBorderColor = LiquidGlassBorder,
                        focusedLabelColor = textSecondary,
                        unfocusedLabelColor = textSecondary,
                        cursorColor = ElectricCobalt
                    )
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showGatewayToken = !showGatewayToken }) {
                        Text(
                            text = if (showGatewayToken) "Hide token" else "Show token",
                            color = VividCyan,
                            fontSize = 12.sp
                        )
                    }
                    if (gatewayTokenConfigured) {
                        TextButton(onClick = { onGatewayTokenChange("") }) {
                            Text(
                                text = "Clear saved token",
                                color = textSecondary,
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                Button(
                    onClick = {
                        // Only the changed half is sent. setGatewayUrl rescans the
                        // network and speaks, so calling it when nothing changed
                        // would make saving a token trigger a pointless scan.
                        if (gatewayUrlInput.trim().trimEnd('/') !=
                            currentGatewayUrl.trim().trimEnd('/')
                        ) {
                            onGatewayUrlChange(gatewayUrlInput)
                        }
                        if (gatewayTokenInput.isNotBlank()) {
                            onGatewayTokenChange(gatewayTokenInput)
                            // Do not keep the secret in composition state after it
                            // has been handed to the repository.
                            gatewayTokenInput = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ElectricCobalt.copy(alpha = 0.2f)
                    ),
                    border = BorderStroke(1.dp, LiquidGlassBorder),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "Save gateway settings",
                        color = textPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Button(
                    onClick = {
                        onGatewayUrlChange("http://192.168.4.1:5000")
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = ElectricCobalt),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Sensors,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Connect to blindsight-setup (192.168.4.1)",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Button(
                    onClick = { showEspWifiPortal = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0x1A00F0FF)),
                    border = BorderStroke(1.dp, VividCyan.copy(alpha = 0.5f)),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = null,
                        tint = VividCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Open ESP Wi-Fi Setup Page (192.168.4.1)",
                        color = VividCyan,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Button(
                    onClick = { onAutoScanGlasses() },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = cardSurface),
                    border = BorderStroke(1.dp, LiquidGlassBorder),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Sensors,
                        contentDescription = null,
                        tint = textPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Scan Hotspot Network for Glasses",
                        color = textPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Pairing Guide: If using glasses in AP mode, connect your phone Wi-Fi to 'blindsight-setup'. Tap 'Open ESP Wi-Fi Setup Page' to configure your hotspot credentials. If using phone hotspot, tap 'Scan Hotspot Network'.",
                    fontSize = 11.sp,
                    color = textSecondary.copy(alpha = 0.85f),
                    lineHeight = 15.sp
                )

                if (discoveredDevices.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Discovered Smart Glasses:",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = VividCyan
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    for (dev in discoveredDevices) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x1A2563EB))
                                .border(1.dp, ElectricCobalt.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                                .clickable { onSelectDiscoveredDevice(dev) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.Sensors,
                                        contentDescription = null,
                                        tint = VividCyan,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = dev.name,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = textPrimary
                                    )
                                }
                                Text(
                                    text = "${dev.identifier} • ${dev.medium.label}",
                                    fontSize = 10.sp,
                                    color = textSecondary
                                )
                            }
                            Button(
                                onClick = { onSelectDiscoveredDevice(dev) },
                                colors = ButtonDefaults.buttonColors(containerColor = ElectricCobalt),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text("Connect", fontSize = 11.sp, color = Color.White)
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Check for updates
            Button(
                onClick = {
                    onDismiss()
                    onCheckUpdates()
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = ElectricCobalt.copy(alpha = 0.2f)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.SystemUpdate,
                    contentDescription = null,
                    tint = VividCyan,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text(text = "Check for App Updates", color = VividCyan, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Read help commands out loud
            Button(
                onClick = onReadHelp,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = cardSurface),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = null,
                    tint = ElectricCobalt,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text(text = "Speak All Commands Help", color = textPrimary, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/**
 * Dropdown Menu Selector for a Tactile Screen Gesture.
 */
@Composable
private fun TactileGestureDropdown(
    gestureLabel: String,
    selectedAction: TactileAction,
    onSelectAction: (TactileAction) -> Unit,
    cardSurface: Color,
    textPrimary: Color,
    textSecondary: Color
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(cardSurface)
            .border(1.dp, LiquidGlassBorder, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = gestureLabel,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = textPrimary
            )

            Box {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(ElectricCobalt.copy(alpha = 0.2f))
                        .border(1.dp, ElectricCobalt.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = selectedAction.label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = VividCyan
                    )
                    Icon(
                        imageVector = Icons.Default.ArrowDropDown,
                        contentDescription = "Select action",
                        tint = VividCyan,
                        modifier = Modifier.size(18.dp)
                    )
                }

                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier
                        .background(Color(0xFF071224))
                        .border(1.dp, LiquidGlassBorder, RoundedCornerShape(12.dp))
                ) {
                    TactileAction.values().forEach { action ->
                        val isSelected = action == selectedAction
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        text = action.label,
                                        fontSize = 13.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isSelected) VividCyan else TextPrimaryWhite
                                    )
                                    Text(
                                        text = action.description,
                                        fontSize = 10.sp,
                                        color = SlateTextMuted
                                    )
                                }
                            },
                            onClick = {
                                onSelectAction(action)
                                expanded = false
                            }
                        )
                    }
                }
            }
        }
    }
}

/**
 * In-app ESP32 Wi-Fi Setup Portal (192.168.4.1) Dialog.
 */
@Composable
fun EspWifiPortalDialog(
    onDismiss: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    // This dialog used to have no idea whether the page it was showing had
    // loaded. With the default WebViewClient a failure leaves a blank white
    // rectangle, which for a blind user is indistinguishable from success - and
    // this is the one screen where getting stuck means the glasses can never be
    // configured. The status below is announced by TalkBack as a live region.
    var pageStatus by remember {
        mutableStateOf("Opening the glasses setup page at 192.168.4.1.")
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.96f)
                .fillMaxHeight(0.90f)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF071224))
                .border(1.dp, LiquidGlassBorder, RoundedCornerShape(20.dp))
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "ESP Wi-Fi Setup Portal",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = "http://192.168.4.1",
                        fontSize = 12.sp,
                        color = VividCyan
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Button(
                        onClick = { webViewRef?.reload() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0x332563EB)),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("Reload", fontSize = 11.sp, color = VividCyan)
                    }

                    Button(
                        onClick = {
                            try {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://192.168.4.1"))
                                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                            } catch (_: Exception) {}
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0x332563EB)),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("Open Browser", fontSize = 11.sp, color = Color.White)
                    }

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close",
                            tint = Color.White
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            settings.cacheMode = WebSettings.LOAD_NO_CACHE
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    pageStatus = "The glasses setup page has loaded. " +
                                        "Choose your Wi-Fi network and type its password."
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    // Only the main frame matters; a failed icon or
                                    // stylesheet must not announce a dead portal.
                                    if (request?.isForMainFrame != true) return
                                    val code = error?.errorCode ?: -1
                                    pageStatus = "Cannot reach the glasses at 192.168.4.1, error $code. " +
                                        "Join the Wi-Fi network named BlindSight-Setup first, then press Reload. " +
                                        "Your phone has no internet while it is joined to that network, which is expected."
                                }
                            }
                            loadUrl("http://192.168.4.1")
                            webViewRef = this
                        }
                    }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = pageStatus,
                fontSize = 12.sp,
                color = VividCyan,
                modifier = Modifier
                    .fillMaxWidth()
                    // Politely announce every change so a screen-reader user hears
                    // that the page loaded, or exactly why it did not.
                    .semantics { liveRegion = LiveRegionMode.Polite }
            )

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                // SSIDs are case sensitive: the firmware opens "BlindSight-Setup",
                // and this note used to say "blindsight-setup".
                text = "Hold the glasses button for three seconds to open the portal. " +
                    "Join the Wi-Fi network named BlindSight-Setup, then reload this page. " +
                    "Your phone has no internet while joined to it, and the portal closes " +
                    "by itself after three minutes.",
                fontSize = 11.sp,
                color = Color(0xFF94A3B8)
            )
        }
    }
}
