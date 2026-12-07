package com.jk.mediaplayer.ui.common

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jk.mediaplayer.extensions.ServerExtensionManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ServerExtensionSection(
    accentColor: Color,
    isDark: Boolean,
    cardBg: Color,
    cardBorder: Color,
    textPrimary: Color,
    textSecondary: Color
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var extensions by remember {
        mutableStateOf(ServerExtensionManager.discoverServerExtensions(context))
    }
    var statusMap by remember {
        mutableStateOf<Map<String, ServerExtensionManager.ServerStatus>>(emptyMap())
    }
    var busyAuthority by remember { mutableStateOf<String?>(null) }
    var passwordDialogAuthority by remember { mutableStateOf<String?>(null) }
    var passwordDraft by remember { mutableStateOf("") }

    fun refreshAll() {
        scope.launch {
            val found = ServerExtensionManager.discoverServerExtensions(context)
            extensions = found
            val next = mutableMapOf<String, ServerExtensionManager.ServerStatus>()
            for (ext in found) {
                ServerExtensionManager.getStatus(context, ext.authority)?.let {
                    next[ext.authority] = it
                }
            }
            statusMap = next
        }
    }

    LaunchedEffect(Unit) { refreshAll() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshAll()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (extensions.isEmpty()) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = cardBg,
            border = BorderStroke(1.dp, cardBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accentColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Devices,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "JK Media Server Extension",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textPrimary
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Not installed. Install the JK Media Server extension APK to stream Music & Videos securely to Desktop & Web browsers over Wi-Fi.",
                        fontSize = 12.5.sp,
                        color = textSecondary,
                        lineHeight = 17.sp
                    )
                }
            }
        }
        return
    }

    extensions.forEach { ext ->
        val status = statusMap[ext.authority]
        val isRunning = status?.running == true
        val isBusy = busyAuthority == ext.authority

        Surface(
            shape = RoundedCornerShape(20.dp),
            color = cardBg,
            border = BorderStroke(
                1.dp,
                if (isRunning) Color(0xFF22C55E).copy(alpha = 0.45f) else cardBorder
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(accentColor.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Devices,
                            contentDescription = null,
                            tint = accentColor,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = ext.name,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "v${ext.versionName}",
                                fontSize = 11.sp,
                                color = textSecondary
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (isRunning) Color(0xFF22C55E) else textSecondary.copy(alpha = 0.5f))
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (isRunning) "Running on Wi-Fi" else "Stopped",
                                fontSize = 12.sp,
                                color = if (isRunning) Color(0xFF22C55E) else textSecondary,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    Switch(
                        checked = isRunning,
                        enabled = !isBusy,
                        onCheckedChange = { enable ->
                            scope.launch {
                                busyAuthority = ext.authority
                                val res = if (enable) {
                                    ServerExtensionManager.startServer(context, ext.authority)
                                } else {
                                    ServerExtensionManager.stopServer(context, ext.authority)
                                }
                                if (res?.needsPermission == true) {
                                    ServerExtensionManager.launchPermissionHelper(context, ext.packageName)
                                } else if (res != null) {
                                    statusMap = statusMap + (ext.authority to res)
                                    delay(350L)
                                    ServerExtensionManager.getStatus(context, ext.authority)?.let {
                                        statusMap = statusMap + (ext.authority to it)
                                    }
                                }
                                busyAuthority = null
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = accentColor
                        )
                    )
                }

                if (ext.description.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = ext.description,
                        fontSize = 12.5.sp,
                        color = textSecondary,
                        lineHeight = 17.sp
                    )
                }

                if (status != null) {
                    if (isRunning) {
                        Spacer(Modifier.height(14.dp))
                        val primaryUrl = status.localUrl.ifBlank { status.url }
                        // mDNS (.local) + IP fallback
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isDark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(alpha = 0.04f),
                            border = BorderStroke(1.dp, cardBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("JK Media Server URL", primaryUrl))
                                    AppToast.show("Copied: $primaryUrl")
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("OPEN IN DESKTOP BROWSER (mDNS)", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = textSecondary, letterSpacing = 0.8.sp)
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = primaryUrl,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = accentColor,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    if (status.localUrl.isNotBlank() && status.url.isNotBlank() && status.localUrl != status.url) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = "IP fallback: ${status.url}",
                                            fontSize = 11.5.sp,
                                            color = textSecondary,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = "Copy URL",
                                    tint = textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        Spacer(Modifier.height(10.dp))
                        // Password or 6-Digit Pairing PIN card
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isDark) Color.White.copy(alpha = 0.05f) else Color.Black.copy(alpha = 0.04f),
                            border = BorderStroke(1.dp, cardBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    if (status.hasPassword) {
                                        Text("SERVER PASSWORD", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = textSecondary, letterSpacing = 0.8.sp)
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = "Custom password active",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFF22C55E)
                                        )
                                    } else {
                                        Text("PAIRING PIN (6 DIGITS)", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = textSecondary, letterSpacing = 0.8.sp)
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = status.pin.chunked(3).joinToString(" "),
                                            fontSize = 20.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = textPrimary,
                                            fontFamily = FontFamily.Monospace,
                                            letterSpacing = 2.sp
                                        )
                                    }
                                }
                                if (!status.hasPassword) {
                                    IconButton(
                                        onClick = {
                                            scope.launch {
                                                ServerExtensionManager.regeneratePin(context, ext.authority)?.let {
                                                    statusMap = statusMap + (ext.authority to it)
                                                    AppToast.show("New Pairing PIN generated")
                                                }
                                            }
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = "New PIN",
                                            tint = accentColor
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        passwordDraft = ""
                                        passwordDialogAuthority = ext.authority
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Lock,
                                        contentDescription = "Set Password",
                                        tint = accentColor
                                    )
                                }
                            }
                        }
                    }

                    // Always allow setting/changing password even when stopped
                    if (!isRunning) {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    passwordDraft = ""
                                    passwordDialogAuthority = ext.authority
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Server Password", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                                Text(
                                    if (status.hasPassword) "Custom password set (tap to change)" else "Using 6-digit PIN (tap to set custom password)",
                                    fontSize = 11.5.sp,
                                    color = textSecondary
                                )
                            }
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = accentColor,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = cardBorder)
                    Spacer(Modifier.height(10.dp))

                    // Share Music & Share Videos toggles
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Share Music Library", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                            Text("Expose audio tracks, albums & art", fontSize = 11.5.sp, color = textSecondary)
                        }
                        Switch(
                            checked = status.musicEnabled,
                            onCheckedChange = { v ->
                                scope.launch {
                                    ServerExtensionManager.setConfig(context, ext.authority, musicEnabled = v)?.let {
                                        statusMap = statusMap + (ext.authority to it)
                                    }
                                }
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = accentColor)
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Share Video Library", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                            Text("Expose video folders, thumbnails & subtitles", fontSize = 11.5.sp, color = textSecondary)
                        }
                        Switch(
                            checked = status.videoEnabled,
                            onCheckedChange = { v ->
                                scope.launch {
                                    ServerExtensionManager.setConfig(context, ext.authority, videoEnabled = v)?.let {
                                        statusMap = statusMap + (ext.authority to it)
                                    }
                                }
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = accentColor)
                        )
                    }

                    if (status.devices.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(color = cardBorder)
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "CONNECTED DEVICES (${status.devices.size})",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = accentColor,
                                letterSpacing = 0.8.sp
                            )
                            Text(
                                "Revoke all",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFF43F5E),
                                modifier = Modifier.clickable {
                                    scope.launch {
                                        ServerExtensionManager.revokeAllDevices(context, ext.authority)?.let {
                                            statusMap = statusMap + (ext.authority to it)
                                            AppToast.show("All browser sessions revoked")
                                        }
                                    }
                                }
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        status.devices.forEach { dev ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(dev.deviceName, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = textPrimary)
                                    Text(dev.ip, fontSize = 11.5.sp, color = textSecondary)
                                }
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            ServerExtensionManager.revokeDevice(context, ext.authority, dev.id)?.let {
                                                statusMap = statusMap + (ext.authority to it)
                                                AppToast.show("Disconnected ${dev.deviceName}")
                                            }
                                        }
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Revoke",
                                        tint = Color(0xFFF43F5E),
                                        modifier = Modifier.size(17.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }

    val dialogAuth = passwordDialogAuthority
    if (dialogAuth != null) {
        val currentHasPass = statusMap[dialogAuth]?.hasPassword == true
        AlertDialog(
            onDismissRequest = { passwordDialogAuthority = null },
            containerColor = cardBg,
            title = {
                Text(
                    text = if (currentHasPass) "Change Server Password" else "Set Server Password",
                    color = textPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column {
                    Text(
                        text = "Protect your desktop/browser Web UI with a custom password instead of a 6-digit PIN.",
                        fontSize = 13.sp,
                        color = textSecondary
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = passwordDraft,
                        onValueChange = { passwordDraft = it },
                        singleLine = true,
                        label = { Text("New Password") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = passwordDraft.trim().length >= 4,
                    onClick = {
                        val pass = passwordDraft.trim()
                        passwordDialogAuthority = null
                        scope.launch {
                            ServerExtensionManager.setPassword(context, dialogAuth, pass)?.let {
                                statusMap = statusMap + (dialogAuth to it)
                                AppToast.show("Server password saved")
                            }
                        }
                    }
                ) {
                    Text("Save", color = accentColor, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                Row {
                    if (currentHasPass) {
                        TextButton(
                            onClick = {
                                passwordDialogAuthority = null
                                scope.launch {
                                    ServerExtensionManager.clearPassword(context, dialogAuth)?.let {
                                        statusMap = statusMap + (dialogAuth to it)
                                        AppToast.show("Switched back to 6-digit PIN")
                                    }
                                }
                            }
                        ) {
                            Text("Use PIN", color = Color(0xFFF43F5E))
                        }
                    }
                    TextButton(onClick = { passwordDialogAuthority = null }) {
                        Text("Cancel", color = textSecondary)
                    }
                }
            }
        )
    }
}
