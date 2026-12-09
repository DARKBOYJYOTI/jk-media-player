package com.jk.mediaplayer.extensions

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.jk.mediaplayer.data.PreferencesManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * Discovers and controls installed JK Media Server extensions
 * (`com.jk.mediaplayer.MEDIA_SERVER_EXTENSION`) from both JK Music and JK Videos.
 */
object ServerExtensionManager {

    const val ACTION_MEDIA_SERVER_EXTENSION = "com.jk.mediaplayer.MEDIA_SERVER_EXTENSION"
    private const val META_AUTHORITY = "com.jk.mediaplayer.extension.authority"
    private const val META_NAME = "com.jk.mediaplayer.extension.name"
    private const val META_DESCRIPTION = "com.jk.mediaplayer.extension.description"
    private const val META_UPDATE_URL = "com.jk.mediaplayer.extension.update_url"

    data class InstalledServerExtension(
        val packageName: String,
        val authority: String,
        val name: String,
        val description: String,
        val versionName: String,
        val versionCode: Long,
        val updateUrl: String? = null,
        val enabled: Boolean = true
    )

    data class PairedClientDevice(
        val id: String,
        val deviceName: String,
        val ip: String,
        val createdAt: Long,
        val lastSeenAt: Long
    )

    data class ServerStatus(
        val running: Boolean,
        val url: String,
        val localUrl: String = "",
        val port: Int,
        val hasPassword: Boolean = false,
        val passwordPreview: String = "",
        val musicEnabled: Boolean,
        val videoEnabled: Boolean,
        val hasPermissions: Boolean,
        val batteryOptIgnored: Boolean = false,
        val needsPermission: Boolean = false,
        val needsPassword: Boolean = false,
        val devices: List<PairedClientDevice> = emptyList()
    )

    fun discoverServerExtensions(context: Context): List<InstalledServerExtension> {
        val pm = context.packageManager
        val intent = Intent(ACTION_MEDIA_SERVER_EXTENSION)
        val services = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, PackageManager.GET_META_DATA)
            }
        } catch (_: Throwable) {
            emptyList()
        }

        val disabledPackages = PreferencesManager(context).getDisabledExtensionPackages()
        val out = mutableListOf<InstalledServerExtension>()
        val seen = mutableSetOf<String>()
        for (ri in services) {
            val svc = ri.serviceInfo ?: continue
            val meta = svc.metaData ?: continue
            val authority = meta.getString(META_AUTHORITY)?.trim().orEmpty()
            if (authority.isEmpty() || !seen.add(authority)) continue
            val name = meta.getString(META_NAME)?.trim()?.takeIf { it.isNotEmpty() } ?: "JK Media Server"
            val desc = meta.getString(META_DESCRIPTION)?.trim().orEmpty()
            val updateUrl = meta.getString(META_UPDATE_URL)?.trim()?.takeIf { it.isNotEmpty() }
            val pkgInfo = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(svc.packageName, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(svc.packageName, 0)
                }
            } catch (_: Throwable) {
                null
            }
            val verName = pkgInfo?.versionName ?: "1.0.0"
            val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo?.longVersionCode ?: 1L
            } else {
                @Suppress("DEPRECATION")
                (pkgInfo?.versionCode?.toLong() ?: 1L)
            }
            out.add(
                InstalledServerExtension(
                    packageName = svc.packageName,
                    authority = authority,
                    name = name,
                    description = desc,
                    versionName = verName,
                    versionCode = verCode,
                    updateUrl = updateUrl,
                    enabled = !disabledPackages.contains(svc.packageName)
                )
            )
        }
        return out
    }

    fun getEnabledServerExtensions(context: Context): List<InstalledServerExtension> =
        discoverServerExtensions(context).filter { it.enabled }

    suspend fun getStatus(context: Context, authority: String): ServerStatus? =
        callProvider(context, authority, "status", null, null)

    suspend fun startServer(context: Context, authority: String): ServerStatus? =
        callProvider(context, authority, "start", null, null)

    suspend fun stopServer(context: Context, authority: String): ServerStatus? =
        callProvider(context, authority, "stop", null, null)

    suspend fun setPassword(context: Context, authority: String, password: String): ServerStatus? =
        callProvider(context, authority, "set_password", password, null)

    suspend fun revokeDevice(context: Context, authority: String, deviceId: String): ServerStatus? =
        callProvider(context, authority, "revoke_device", deviceId, null)

    suspend fun revokeAllDevices(context: Context, authority: String): ServerStatus? =
        callProvider(context, authority, "revoke_all", null, null)

    suspend fun setConfig(
        context: Context,
        authority: String,
        musicEnabled: Boolean? = null,
        videoEnabled: Boolean? = null
    ): ServerStatus? {
        val extras = Bundle().apply {
            if (musicEnabled != null) putBoolean("music_enabled", musicEnabled)
            if (videoEnabled != null) putBoolean("video_enabled", videoEnabled)
        }
        return callProvider(context, authority, "set_config", null, extras)
    }

    fun launchPermissionHelper(context: Context, packageName: String) {
        try {
            val intent = Intent().apply {
                component = ComponentName(packageName, "$packageName.ServerPermissionActivity")
                putExtra("extra_auto_start", true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    fun launchBatteryOptHelper(context: Context, packageName: String) {
        try {
            val intent = Intent().apply {
                component = ComponentName(packageName, "$packageName.ServerPermissionActivity")
                putExtra("extra_request_battery_opt", true)
                putExtra("extra_auto_start", false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    private suspend fun callProvider(
        context: Context,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle?
    ): ServerStatus? = withContext(Dispatchers.IO) {
        try {
            val uri = Uri.parse("content://$authority")
            val res = context.contentResolver.call(uri, method, arg, extras) ?: return@withContext null
            parseStatus(res)
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseStatus(b: Bundle): ServerStatus {
        val devices = mutableListOf<PairedClientDevice>()
        val raw = b.getString("devices_json").orEmpty()
        if (raw.isNotBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    devices.add(
                        PairedClientDevice(
                            id = obj.optString("id"),
                            deviceName = obj.optString("deviceName", "Browser"),
                            ip = obj.optString("ip", ""),
                            createdAt = obj.optLong("createdAt", 0L),
                            lastSeenAt = obj.optLong("lastSeenAt", 0L)
                        )
                    )
                }
            } catch (_: Throwable) {
            }
        }
        return ServerStatus(
            running = b.getBoolean("running", false),
            url = b.getString("url").orEmpty(),
            localUrl = b.getString("local_url").orEmpty(),
            port = b.getInt("port", 8080),
            hasPassword = b.getBoolean("has_password", false),
            passwordPreview = b.getString("password_preview").orEmpty(),
            musicEnabled = b.getBoolean("music_enabled", true),
            videoEnabled = b.getBoolean("video_enabled", true),
            hasPermissions = b.getBoolean("has_permissions", false),
            batteryOptIgnored = b.getBoolean("battery_opt_ignored", false),
            needsPermission = b.getBoolean("needs_permission", false),
            needsPassword = b.getBoolean("needs_password", false),
            devices = devices
        )
    }
}
