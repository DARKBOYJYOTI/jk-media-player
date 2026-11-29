package com.jk.mediaplayer.ui.common

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.RingVolume
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jk.mediaplayer.util.RingtoneHelper

/**
 * Industry-standard permission onboarding modal shown only when required storage/media
 * permission has not been granted yet. Allows granting All Files Access (Android 11+) or
 * storage access, plus optional playback notification access on Android 13+.
 */
@Composable
fun StoragePermissionOnboardingModal(
    appName: String,
    accentColor: Color,
    isDark: Boolean,
    hasStoragePermission: Boolean,
    hasNotificationPermission: Boolean,
    onAllowStorage: () -> Unit,
    onAllowNotifications: () -> Unit,
    onDismiss: () -> Unit
) {
    val config = LocalConfiguration.current
    val isCompact = config.screenWidthDp <= 360 || config.screenHeightDp <= 680

    val surfaceColor = if (isDark) Color(0xFF161722) else Color.White
    val cardColor = if (isDark) Color(0xFF1F2130) else Color(0xFFF4F6FA)
    val borderColor = if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f)
    val textPrimary = if (isDark) Color.White else Color(0xFF14161F)
    val textSecondary = if (isDark) Color(0xFFA6ACBE) else Color(0xFF5A6072)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            shape = RoundedCornerShape(if (isCompact) 22.dp else 26.dp),
            color = surfaceColor,
            border = BorderStroke(1.dp, borderColor),
            shadowElevation = 16.dp,
            modifier = Modifier
                .padding(horizontal = if (isCompact) 16.dp else 20.dp, vertical = 16.dp)
                .widthIn(max = 400.dp)
                .heightIn(max = (config.screenHeightDp * 0.88f).dp)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = if (isCompact) 16.dp else 22.dp, vertical = if (isCompact) 18.dp else 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(if (isCompact) 48.dp else 56.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = if (isDark) 0.20f else 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Security,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(if (isCompact) 24.dp else 28.dp)
                    )
                }

                Spacer(modifier = Modifier.height(if (isCompact) 10.dp else 14.dp))

                Text(
                    text = "Permissions Needed",
                    color = textPrimary,
                    fontSize = if (isCompact) 18.sp else 20.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = "$appName needs access to your device media to scan folders, play local files, edit tags, and save ringtones.",
                    color = textSecondary,
                    fontSize = if (isCompact) 12.sp else 13.sp,
                    lineHeight = if (isCompact) 17.sp else 19.sp,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(if (isCompact) 14.dp else 18.dp))

                PermissionRowCard(
                    icon = Icons.Default.FolderOpen,
                    title = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "All Files Access" else "Storage Access",
                    description = "Required to scan local media folders, edit metadata tags, and manage files.",
                    granted = hasStoragePermission,
                    required = true,
                    isCompact = isCompact,
                    accentColor = accentColor,
                    cardColor = cardColor,
                    borderColor = borderColor,
                    textPrimary = textPrimary,
                    textSecondary = textSecondary,
                    onAllow = onAllowStorage
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Spacer(modifier = Modifier.height(if (isCompact) 8.dp else 10.dp))
                    PermissionRowCard(
                        icon = Icons.Default.NotificationsActive,
                        title = "Playback Controls",
                        description = "Shows play, pause, and skip controls on the lock screen and notification shade.",
                        granted = hasNotificationPermission,
                        required = false,
                        isCompact = isCompact,
                        accentColor = accentColor,
                        cardColor = cardColor,
                        borderColor = borderColor,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                        onAllow = onAllowNotifications
                    )
                }

                Spacer(modifier = Modifier.height(if (isCompact) 14.dp else 18.dp))

                Button(
                    onClick = {
                        if (!hasStoragePermission) {
                            onAllowStorage()
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
                            onAllowNotifications()
                        } else {
                            onDismiss()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accentColor,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(vertical = if (isCompact) 11.dp else 13.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (!hasStoragePermission) "Allow Storage Access" else "Continue",
                        fontSize = if (isCompact) 14.sp else 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(vertical = 6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Not Now",
                        color = textSecondary,
                        fontSize = if (isCompact) 13.sp else 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

/**
 * Industry-standard permission modal shown before opening the Ringtone Cutter whenever
 * Modify System Settings (WRITE_SETTINGS) is not yet granted. Auto-proceeds on resume
 * as soon as the user enables the permission in Android Settings.
 */
@Composable
fun WriteSettingsPermissionModal(
    accentColor: Color,
    isDark: Boolean,
    onPermissionGranted: () -> Unit,
    onContinueWithoutPermission: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Automatically proceed into the ringtone cutter as soon as the user returns with permission granted.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && RingtoneHelper.checkWriteSettingsPermission(context)) {
                onPermissionGranted()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val config = LocalConfiguration.current
    val isCompact = config.screenWidthDp <= 360 || config.screenHeightDp <= 680

    val surfaceColor = if (isDark) Color(0xFF161722) else Color.White
    val cardColor = if (isDark) Color(0xFF1F2130) else Color(0xFFF4F6FA)
    val borderColor = if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f)
    val textPrimary = if (isDark) Color.White else Color(0xFF14161F)
    val textSecondary = if (isDark) Color(0xFFA6ACBE) else Color(0xFF5A6072)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            shape = RoundedCornerShape(if (isCompact) 22.dp else 26.dp),
            color = surfaceColor,
            border = BorderStroke(1.dp, borderColor),
            shadowElevation = 16.dp,
            modifier = Modifier
                .padding(horizontal = if (isCompact) 16.dp else 20.dp, vertical = 16.dp)
                .widthIn(max = 400.dp)
                .heightIn(max = (config.screenHeightDp * 0.88f).dp)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = if (isCompact) 16.dp else 22.dp, vertical = if (isCompact) 18.dp else 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(if (isCompact) 48.dp else 56.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = if (isDark) 0.20f else 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.RingVolume,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(if (isCompact) 24.dp else 28.dp)
                    )
                }

                Spacer(modifier = Modifier.height(if (isCompact) 10.dp else 14.dp))

                Text(
                    text = "Allow Ringtone Access",
                    color = textPrimary,
                    fontSize = if (isCompact) 18.sp else 20.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = "To set a trimmed track as your phone ringtone, notification sound, or alarm, Android requires Modify System Settings permission.",
                    color = textSecondary,
                    fontSize = if (isCompact) 12.sp else 13.sp,
                    lineHeight = if (isCompact) 17.sp else 19.sp,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(if (isCompact) 14.dp else 16.dp))

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = cardColor,
                    border = BorderStroke(1.dp, borderColor),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(if (isCompact) 11.dp else 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (isCompact) 34.dp else 38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(accentColor.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = null,
                                tint = accentColor,
                                modifier = Modifier.size(if (isCompact) 18.dp else 20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Modify System Settings",
                                color = textPrimary,
                                fontSize = if (isCompact) 13.sp else 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Used strictly to apply your chosen ringtone or alarm.",
                                color = textSecondary,
                                fontSize = if (isCompact) 11.5.sp else 12.sp,
                                lineHeight = 15.5.sp
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(if (isCompact) 14.dp else 18.dp))

                Button(
                    onClick = { RingtoneHelper.requestWriteSettingsPermission(context) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accentColor,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(vertical = if (isCompact) 11.dp else 13.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Allow in Settings",
                        fontSize = if (isCompact) 14.sp else 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedButton(
                    onClick = onContinueWithoutPermission,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, borderColor),
                    contentPadding = PaddingValues(vertical = if (isCompact) 10.dp else 12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Trim & Save Only",
                        color = textPrimary,
                        fontSize = if (isCompact) 13.sp else 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))

                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(vertical = 6.dp)
                ) {
                    Text(
                        text = "Cancel",
                        color = textSecondary,
                        fontSize = if (isCompact) 13.sp else 13.5.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionRowCard(
    icon: ImageVector,
    title: String,
    description: String,
    granted: Boolean,
    required: Boolean,
    isCompact: Boolean,
    accentColor: Color,
    cardColor: Color,
    borderColor: Color,
    textPrimary: Color,
    textSecondary: Color,
    onAllow: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = cardColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(if (isCompact) 11.dp else 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(if (isCompact) 34.dp else 38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (granted) Color(0xFF22C55E).copy(alpha = 0.16f)
                        else accentColor.copy(alpha = 0.14f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (granted) Icons.Default.CheckCircle else icon,
                    contentDescription = null,
                    tint = if (granted) Color(0xFF22C55E) else accentColor,
                    modifier = Modifier.size(if (isCompact) 18.dp else 20.dp)
                )
            }

            Spacer(modifier = Modifier.width(10.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        color = textPrimary,
                        fontSize = if (isCompact) 13.sp else 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = when {
                            granted -> "Allowed"
                            required -> "Required"
                            else -> "Optional"
                        },
                        color = when {
                            granted -> Color(0xFF22C55E)
                            required -> accentColor
                            else -> textSecondary
                        },
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = description,
                    color = textSecondary,
                    fontSize = if (isCompact) 11.5.sp else 12.sp,
                    lineHeight = 15.5.sp
                )
            }

            if (!granted) {
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = accentColor.copy(alpha = 0.14f),
                    onClick = onAllow
                ) {
                    Text(
                        text = "Allow",
                        color = accentColor,
                        fontSize = if (isCompact) 11.5.sp else 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = if (isCompact) 10.dp else 12.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}
