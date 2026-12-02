package com.jk.mediaplayer.party

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.jk.mediaplayer.extensions.MusicExtensionManager
import com.jk.mediaplayer.model.AudioItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

enum class PartyRole {
    NONE, HOST, GUEST
}

data class DiscoveredRoom(
    val roomId: String,
    val hostName: String,
    val ip: String,
    val port: Int,
    val listenerCount: Int,
    val lastSeenMs: Long
)

data class PartyGuest(
    val id: String,
    val name: String,
    val hasExtension: Boolean
)

data class MissingExtensionAlert(
    val guestId: String,
    val guestName: String
)

data class PartyStateSnapshot(
    val role: PartyRole = PartyRole.NONE,
    val hostName: String = "",
    val pairingCode: String = "",
    val hostIp: String = "",
    val serverPort: Int = 0,
    val guests: List<PartyGuest> = emptyList(),
    val statusMessage: String = ""
)

data class RemotePartyState(
    val track: AudioItem,
    val isPlaying: Boolean,
    val positionMs: Long,
    val serverTimeMs: Long,
    val estimatedOffsetMs: Long,
    val isExtensionTrack: Boolean
)

/**
 * Local Wi-Fi & Mobile Hotspot Play Party engine.
 *
 * Uses a single dynamic TCP [ServerSocket] for both:
 * - `PARTY\n` bidirectional newline-delimited JSON control + clock sync (`PING`/`PONG`)
 * - `GET /track/<id>` (HTTP 200/206 Range streaming for local MP3/FLAC) & `GET /art/<id>`
 *
 * Discovery runs via dual UDP broadcast (works reliably on Android Hotspots) + Android NSD (`_jkparty._tcp`).
 */
object PlayPartyManager {

    private const val DISCOVERY_PORT = 45891
    private const val NSD_TYPE = "_jkparty._tcp."
    private const val ROOM_STALE_MS = 6_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _partyState = MutableStateFlow(PartyStateSnapshot())
    val partyState: StateFlow<PartyStateSnapshot> = _partyState.asStateFlow()

    private val _discoveredRooms = MutableStateFlow<List<DiscoveredRoom>>(emptyList())
    val discoveredRooms: StateFlow<List<DiscoveredRoom>> = _discoveredRooms.asStateFlow()

    private val _missingExtensionAlert = MutableStateFlow<MissingExtensionAlert?>(null)
    val missingExtensionAlert: StateFlow<MissingExtensionAlert?> = _missingExtensionAlert.asStateFlow()

    private val _pendingStartTrack = MutableStateFlow<AudioItem?>(null)
    val pendingStartTrack: StateFlow<AudioItem?> = _pendingStartTrack.asStateFlow()

    fun requestStartWithTrack(track: AudioItem) {
        _pendingStartTrack.value = track
    }

    fun clearPendingStartTrack() {
        _pendingStartTrack.value = null
    }

    private var appContext: Context? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // Host runtime
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var beaconJob: Job? = null
    private var nsdRegListener: NsdManager.RegistrationListener? = null
    private val hostRoomId: String = UUID.randomUUID().toString().take(8)
    private val guestsMap = ConcurrentHashMap<String, GuestConnection>()
    private val hostedTrackMap = ConcurrentHashMap<Long, AudioItem>()
    @Volatile private var lastHostStateJson: JSONObject? = null
    private var hostStateProvider: (() -> Triple<AudioItem?, Boolean, Long>)? = null

    // Guest runtime
    private var guestSocket: Socket? = null
    private var guestWriter: BufferedWriter? = null
    private var guestReadJob: Job? = null
    private var guestPingJob: Job? = null
    @Volatile private var guestClockOffsetMs: Long = 0L
    private var onRemoteState: ((RemotePartyState) -> Unit)? = null
    private var onGuestEnded: ((String) -> Unit)? = null

    // Discovery runtime
    private var discoveryJob: Job? = null
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null
    private val discoveredMap = ConcurrentHashMap<String, DiscoveredRoom>()
    private var discoveryRefCount = 0

    private class GuestConnection(
        val id: String,
        val name: String,
        val hasExtension: Boolean,
        val socket: Socket,
        val writer: BufferedWriter
    )

    fun attachServiceCallbacks(
        context: Context,
        hostProvider: () -> Triple<AudioItem?, Boolean, Long>,
        onApplyRemoteState: (RemotePartyState) -> Unit,
        onPartyClosedForGuest: (String) -> Unit
    ) {
        appContext = context.applicationContext
        hostStateProvider = hostProvider
        onRemoteState = onApplyRemoteState
        onGuestEnded = onPartyClosedForGuest
    }

    fun dismissMissingExtensionAlert() {
        _missingExtensionAlert.value = null
    }

    fun kickGuest(guestId: String) {
        val conn = guestsMap.remove(guestId) ?: return
        scope.launch {
            try {
                sendJsonLine(conn.writer, JSONObject().put("type", "ended").put("reason", "Removed by host"))
                conn.socket.close()
            } catch (_: Exception) {}
            updateHostGuestSnapshot()
        }
        if (_missingExtensionAlert.value?.guestId == guestId) {
            _missingExtensionAlert.value = null
        }
    }

    fun startHosting(context: Context, hostName: String): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        stopPartyInternal(notifyGuests = true)

        val cleanName = hostName.trim().ifBlank { "Host" }
        val code = Random.nextInt(1000, 10000).toString()

        return try {
            val srv = ServerSocket(0)
            serverSocket = srv
            val port = srv.localPort
            val localIp = findBestLocalIpv4() ?: "127.0.0.1"

            acquireWifiLock(ctx)
            _partyState.value = PartyStateSnapshot(
                role = PartyRole.HOST,
                hostName = cleanName,
                pairingCode = code,
                hostIp = localIp,
                serverPort = port,
                guests = emptyList(),
                statusMessage = "Waiting for friends on Wi-Fi or Hotspot"
            )

            acceptJob = scope.launch { runAcceptLoop(srv) }
            beaconJob = scope.launch { runHostBeaconLoop(cleanName, port) }
            registerNsdService(ctx, cleanName, port)

            // Snapshot current track immediately if one is already loaded
            hostStateProvider?.invoke()?.let { (trk, playing, pos) ->
                if (trk != null) broadcastHostState(trk, playing, pos)
            }
            true
        } catch (_: Exception) {
            stopPartyInternal(notifyGuests = false)
            false
        }
    }

    fun broadcastHostState(track: AudioItem, isPlaying: Boolean, positionMs: Long) {
        if (_partyState.value.role != PartyRole.HOST) return
        hostedTrackMap[track.id] = track

        val json = JSONObject().apply {
            put("type", "state")
            put("id", track.id)
            put("title", track.title)
            put("artist", track.artist)
            put("album", track.album)
            put("duration", track.duration)
            put("isExt", MusicExtensionManager.isExtensionPath(track.path))
            put("extPath", if (MusicExtensionManager.isExtensionPath(track.path)) track.path else "")
            put("artUrl", track.onlineArtUrl ?: "")
            put("formatBadge", track.formatBadge)
            put("isPlaying", isPlaying)
            put("positionMs", positionMs.coerceAtLeast(0L))
            put("serverTimeMs", System.currentTimeMillis())
        }
        lastHostStateJson = json

        scope.launch {
            for ((id, guest) in guestsMap) {
                if (!sendJsonLine(guest.writer, json)) {
                    guestsMap.remove(id)
                    try { guest.socket.close() } catch (_: Exception) {}
                }
            }
            updateHostGuestSnapshot()
        }
    }

    fun joinParty(
        context: Context,
        roomIp: String,
        roomPort: Int,
        pairingCode: String,
        guestName: String,
        onResult: (Boolean, String) -> Unit
    ) {
        val ctx = context.applicationContext
        appContext = ctx
        stopPartyInternal(notifyGuests = true)

        val cleanName = guestName.trim().ifBlank { "Guest" }
        val cleanCode = pairingCode.trim()
        val hasExtension = MusicExtensionManager.getEnabledExtensions(ctx).isNotEmpty()

        scope.launch {
            try {
                val sock = Socket()
                sock.connect(InetSocketAddress(roomIp.trim(), roomPort), 5_000)
                sock.tcpNoDelay = true
                val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))

                writer.write("PARTY\n")
                val joinReq = JSONObject()
                    .put("type", "join")
                    .put("code", cleanCode)
                    .put("name", cleanName)
                    .put("hasExtension", hasExtension)
                writer.write(joinReq.toString())
                writer.write("\n")
                writer.flush()

                sock.soTimeout = 5_000
                val firstLine = reader.readLine() ?: throw IllegalStateException("Host did not respond")
                sock.soTimeout = 0
                val resp = JSONObject(firstLine)
                if (resp.optString("type") != "join_ok") {
                    val err = resp.optString("message", "Invalid pairing code")
                    try { sock.close() } catch (_: Exception) {}
                    withContext(Dispatchers.Main) { onResult(false, err) }
                    return@launch
                }

                val hostName = resp.optString("hostName", "Host")
                guestSocket = sock
                guestWriter = writer
                guestClockOffsetMs = 0L
                acquireWifiLock(ctx)

                _partyState.value = PartyStateSnapshot(
                    role = PartyRole.GUEST,
                    hostName = hostName,
                    pairingCode = cleanCode,
                    hostIp = roomIp.trim(),
                    serverPort = roomPort,
                    statusMessage = "Connected to $hostName's party"
                )

                guestReadJob = scope.launch { runGuestReadLoop(reader, roomIp.trim(), roomPort) }
                guestPingJob = scope.launch { runGuestPingLoop(writer) }

                withContext(Dispatchers.Main) { onResult(true, "Joined $hostName's party") }
            } catch (e: Exception) {
                stopPartyInternal(notifyGuests = false)
                withContext(Dispatchers.Main) {
                    onResult(false, e.message ?: "Could not connect to host")
                }
            }
        }
    }

    fun stopParty() {
        stopPartyInternal(notifyGuests = true)
    }

    private fun stopPartyInternal(notifyGuests: Boolean) {
        val prevRole = _partyState.value.role
        acceptJob?.cancel(); acceptJob = null
        beaconJob?.cancel(); beaconJob = null
        guestPingJob?.cancel(); guestPingJob = null
        guestReadJob?.cancel(); guestReadJob = null

        appContext?.let { unregisterNsdService(it) }

        if (notifyGuests && prevRole == PartyRole.HOST) {
            val endMsg = JSONObject().put("type", "ended").put("reason", "Host ended the party")
            for (guest in guestsMap.values) {
                try { sendJsonLine(guest.writer, endMsg) } catch (_: Exception) {}
                try { guest.socket.close() } catch (_: Exception) {}
            }
        } else {
            for (guest in guestsMap.values) {
                try { guest.socket.close() } catch (_: Exception) {}
            }
        }
        guestsMap.clear()
        hostedTrackMap.clear()
        lastHostStateJson = null

        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null

        try { guestSocket?.close() } catch (_: Exception) {}
        guestSocket = null
        guestWriter = null
        guestClockOffsetMs = 0L

        releaseWifiLock()
        _missingExtensionAlert.value = null
        _partyState.value = PartyStateSnapshot()
    }

    fun startRoomDiscovery(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        discoveryRefCount++
        if (discoveryJob?.isActive == true) return

        discoveredMap.clear()
        _discoveredRooms.value = emptyList()

        discoveryJob = scope.launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1_500
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                val buf = ByteArray(1024)
                while (isActive) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val json = JSONObject(msg)
                        if (json.optString("proto") == "jkparty_v1") {
                            val rId = json.optString("roomId")
                            if (rId.isNotBlank() && rId != hostRoomId) {
                                val ip = packet.address?.hostAddress ?: continue
                                val room = DiscoveredRoom(
                                    roomId = rId,
                                    hostName = json.optString("hostName", "Host"),
                                    ip = ip,
                                    port = json.optInt("port", 0),
                                    listenerCount = json.optInt("listeners", 1),
                                    lastSeenMs = System.currentTimeMillis()
                                )
                                if (room.port > 0) {
                                    discoveredMap[rId] = room
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Socket timeout or malformed packet — prune stale rooms below
                    }
                    pruneAndEmitRooms()
                }
            } catch (_: Exception) {
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }
        startNsdDiscovery(ctx)
    }

    fun stopRoomDiscovery() {
        discoveryRefCount = (discoveryRefCount - 1).coerceAtLeast(0)
        if (discoveryRefCount > 0) return
        discoveryJob?.cancel()
        discoveryJob = null
        appContext?.let { stopNsdDiscovery(it) }
    }

    private fun pruneAndEmitRooms() {
        val now = System.currentTimeMillis()
        val iter = discoveredMap.entries.iterator()
        while (iter.hasNext()) {
            if (now - iter.next().value.lastSeenMs > ROOM_STALE_MS) {
                iter.remove()
            }
        }
        _discoveredRooms.value = discoveredMap.values.sortedBy { it.hostName.lowercase() }
    }

    private suspend fun runHostBeaconLoop(hostName: String, port: Int) {
        var udp: DatagramSocket? = null
        try {
            udp = DatagramSocket().apply { broadcast = true }
            while (scope.isActive && _partyState.value.role == PartyRole.HOST) {
                val payload = JSONObject()
                    .put("proto", "jkparty_v1")
                    .put("roomId", hostRoomId)
                    .put("hostName", hostName)
                    .put("port", port)
                    .put("listeners", guestsMap.size + 1)
                    .toString()
                    .toByteArray(Charsets.UTF_8)

                for (target in getBroadcastAddresses()) {
                    try {
                        udp.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                    } catch (_: Exception) {}
                }
                delay(1_500L)
            }
        } catch (_: Exception) {
        } finally {
            try { udp?.close() } catch (_: Exception) {}
        }
    }

    private suspend fun runAcceptLoop(srv: ServerSocket) {
        while (scope.isActive && !srv.isClosed) {
            try {
                val client = srv.accept()
                scope.launch { handleHostClient(client) }
            } catch (_: Exception) {
                if (srv.isClosed) break
            }
        }
    }

    private fun handleHostClient(socket: Socket) {
        try {
            val rawIn = BufferedInputStream(socket.getInputStream())
            val firstLine = readLineCrLf(rawIn) ?: run {
                socket.close()
                return
            }
            if (firstLine == "PARTY") {
                handleHostPartyControl(socket, rawIn)
            } else if (firstLine.startsWith("GET ") || firstLine.startsWith("HEAD ")) {
                handleHostHttpRequest(socket, rawIn, firstLine)
            } else {
                socket.close()
            }
        } catch (_: Exception) {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleHostPartyControl(socket: Socket, rawIn: InputStream) {
        var guestId: String? = null
        try {
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(rawIn, Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

            val joinLine = reader.readLine() ?: return
            val joinJson = JSONObject(joinLine)
            if (joinJson.optString("type") != "join") return

            val code = joinJson.optString("code").trim()
            val expectedCode = _partyState.value.pairingCode
            if (code != expectedCode || expectedCode.isBlank()) {
                sendJsonLine(writer, JSONObject().put("type", "join_err").put("message", "Invalid 4-digit pairing code"))
                return
            }

            val id = UUID.randomUUID().toString().take(8)
            val name = joinJson.optString("name", "Guest").trim().ifBlank { "Guest" }
            val hasExt = joinJson.optBoolean("hasExtension", false)
            guestId = id

            val conn = GuestConnection(id, name, hasExt, socket, writer)
            guestsMap[id] = conn
            updateHostGuestSnapshot()

            sendJsonLine(
                writer,
                JSONObject()
                    .put("type", "join_ok")
                    .put("hostName", _partyState.value.hostName)
            )

            // Sync current playback state immediately
            val live = hostStateProvider?.invoke()
            if (live?.first != null) {
                broadcastHostState(live.first!!, live.second, live.third)
            } else {
                lastHostStateJson?.let { sendJsonLine(writer, it) }
            }

            if (!hasExt) {
                _missingExtensionAlert.value = MissingExtensionAlert(id, name)
            }

            while (true) {
                val line = reader.readLine() ?: break
                val msg = try { JSONObject(line) } catch (_: Exception) { continue }
                if (msg.optString("type") == "ping") {
                    val t2 = System.currentTimeMillis()
                    val t1 = msg.optLong("t1", 0L)
                    sendJsonLine(
                        writer,
                        JSONObject()
                            .put("type", "pong")
                            .put("t1", t1)
                            .put("t2", t2)
                            .put("t3", System.currentTimeMillis())
                    )
                }
            }
        } catch (_: Exception) {
        } finally {
            if (guestId != null) {
                guestsMap.remove(guestId)
                updateHostGuestSnapshot()
            }
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleHostHttpRequest(socket: Socket, rawIn: InputStream, requestLine: String) {
        val parts = requestLine.split(" ")
        val method = parts.getOrNull(0) ?: "GET"
        val path = parts.getOrNull(1) ?: "/"

        var rangeHeader: String? = null
        while (true) {
            val h = readLineCrLf(rawIn) ?: break
            if (h.isEmpty()) break
            if (h.startsWith("Range:", ignoreCase = true)) {
                rangeHeader = h.substringAfter(':').trim()
            }
        }

        val out = socket.getOutputStream()
        when {
            path.startsWith("/track/") -> {
                val trackId = path.removePrefix("/track/").substringBefore('?').toLongOrNull()
                val track = trackId?.let { hostedTrackMap[it] }
                if (track == null || MusicExtensionManager.isExtensionPath(track.path)) {
                    writeHttpError(out, 404, "Track not available")
                    return
                }
                serveLocalAudio(out, track, method == "HEAD", rangeHeader)
            }
            path.startsWith("/art/") -> {
                val trackId = path.removePrefix("/art/").substringBefore('?').toLongOrNull()
                val track = trackId?.let { hostedTrackMap[it] }
                if (track == null) {
                    writeHttpError(out, 404, "Art not found")
                    return
                }
                serveLocalAlbumArt(out, track)
            }
            else -> writeHttpError(out, 404, "Not found")
        }
    }

    private fun serveLocalAudio(out: OutputStream, track: AudioItem, headOnly: Boolean, rangeHeader: String?) {
        val file = if (track.path.isNotBlank()) File(track.path) else null
        if (file != null && file.exists() && file.canRead()) {
            val totalLen = file.length()
            val (start, end, isPartial) = parseByteRange(rangeHeader, totalLen)
            val contentLen = (end - start + 1).coerceAtLeast(0L)
            val status = if (isPartial) "206 Partial Content" else "200 OK"
            val headers = buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: ${guessMimeType(track.path)}\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: $contentLen\r\n")
                if (isPartial) {
                    append("Content-Range: bytes $start-$end/$totalLen\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.US_ASCII))
            if (!headOnly && contentLen > 0L) {
                FileInputStream(file).use { fis ->
                    var toSkip = start
                    while (toSkip > 0L) {
                        val skipped = fis.skip(toSkip)
                        if (skipped <= 0L) break
                        toSkip -= skipped
                    }
                    val buf = ByteArray(32 * 1024)
                    var remaining = contentLen
                    while (remaining > 0L) {
                        val read = fis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        remaining -= read
                    }
                }
            }
            out.flush()
            return
        }

        // Fallback via ContentResolver if direct File access is unavailable under scoped storage
        val ctx = appContext ?: run { writeHttpError(out, 404, "Unavailable"); return }
        val bytes = try {
            ctx.contentResolver.openInputStream(track.uri)?.use { it.readBytes() }
        } catch (_: Exception) { null }
        if (bytes == null) {
            writeHttpError(out, 404, "File not readable")
            return
        }
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.US_ASCII))
        if (!headOnly) out.write(bytes)
        out.flush()
    }

    private fun serveLocalAlbumArt(out: OutputStream, track: AudioItem) {
        val ctx = appContext
        var bytes: ByteArray? = null
        if (ctx != null && track.albumArtUri != null) {
            bytes = try {
                ctx.contentResolver.openInputStream(track.albumArtUri)?.use { it.readBytes() }
            } catch (_: Exception) { null }
        }
        if (bytes == null && track.path.isNotBlank() && File(track.path).exists()) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(track.path)
                bytes = mmr.embeddedPicture
            } catch (_: Exception) {
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }
        }
        if (bytes == null) {
            writeHttpError(out, 404, "No art")
            return
        }
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private suspend fun runGuestReadLoop(reader: BufferedReader, hostIp: String, hostPort: Int) {
        var disconnectReason = "Disconnected from host"
        try {
            while (scope.isActive) {
                val line = reader.readLine() ?: break
                val msg = try { JSONObject(line) } catch (_: Exception) { continue }
                when (msg.optString("type")) {
                    "pong" -> {
                        val t4 = System.currentTimeMillis()
                        val t1 = msg.optLong("t1", 0L)
                        val t2 = msg.optLong("t2", 0L)
                        val t3 = msg.optLong("t3", 0L)
                        if (t1 > 0L && t2 > 0L && t3 > 0L) {
                            guestClockOffsetMs = ((t2 - t1) + (t3 - t4)) / 2L
                        }
                    }
                    "state" -> {
                        val trackId = msg.optLong("id", 0L)
                        val title = msg.optString("title", "Unknown Track")
                        val artist = msg.optString("artist", "Unknown Artist")
                        val album = msg.optString("album", "Play Party")
                        val duration = msg.optLong("duration", 0L)
                        val isExt = msg.optBoolean("isExt", false)
                        val extPath = msg.optString("extPath", "")
                        val remoteArtUrl = msg.optString("artUrl", "").takeIf { it.isNotBlank() }
                        val formatBadge = msg.optString("formatBadge", "Play Party")
                        val isPlaying = msg.optBoolean("isPlaying", false)
                        val positionMs = msg.optLong("positionMs", 0L)
                        val serverTimeMs = msg.optLong("serverTimeMs", System.currentTimeMillis())

                        val trackPath = if (isExt && extPath.isNotBlank()) {
                            extPath
                        } else {
                            "http://$hostIp:$hostPort/track/$trackId"
                        }
                        val artUrl = remoteArtUrl ?: if (!isExt) {
                            "http://$hostIp:$hostPort/art/$trackId"
                        } else null

                        val item = AudioItem(
                            id = trackId,
                            title = title,
                            artist = artist,
                            album = album,
                            duration = duration,
                            path = trackPath,
                            uri = Uri.parse(trackPath),
                            albumArtUri = null,
                            onlineArtUrl = artUrl,
                            folderName = "Play Party",
                            folderPath = "",
                            formatBadge = formatBadge
                        )
                        val state = RemotePartyState(
                            track = item,
                            isPlaying = isPlaying,
                            positionMs = positionMs,
                            serverTimeMs = serverTimeMs,
                            estimatedOffsetMs = guestClockOffsetMs,
                            isExtensionTrack = isExt
                        )
                        withContext(Dispatchers.Main) {
                            onRemoteState?.invoke(state)
                        }
                    }
                    "ended" -> {
                        disconnectReason = msg.optString("reason", "Host ended the party")
                        break
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (_partyState.value.role == PartyRole.GUEST) {
                stopPartyInternal(notifyGuests = false)
                withContext(Dispatchers.Main) {
                    onGuestEnded?.invoke(disconnectReason)
                }
            }
        }
    }

    private suspend fun runGuestPingLoop(writer: BufferedWriter) {
        while (scope.isActive && _partyState.value.role == PartyRole.GUEST) {
            val ping = JSONObject()
                .put("type", "ping")
                .put("t1", System.currentTimeMillis())
            if (!sendJsonLine(writer, ping)) break
            delay(4_000L)
        }
    }

    private fun updateHostGuestSnapshot() {
        val current = _partyState.value
        if (current.role != PartyRole.HOST) return
        val list = guestsMap.values.map { PartyGuest(it.id, it.name, it.hasExtension) }
            .sortedBy { it.name.lowercase() }
        _partyState.value = current.copy(
            guests = list,
            statusMessage = if (list.isEmpty()) "Waiting for friends on Wi-Fi or Hotspot"
            else "${list.size} listener(s) connected"
        )
    }

    private fun registerNsdService(context: Context, hostName: String, port: Int) {
        try {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            val info = NsdServiceInfo().apply {
                serviceName = "JKParty_${hostName.take(18)}_$hostRoomId"
                serviceType = NSD_TYPE
                setPort(port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            nsdRegListener = listener
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {}
    }

    private fun unregisterNsdService(context: Context) {
        val listener = nsdRegListener ?: return
        nsdRegListener = null
        try {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            nsd?.unregisterService(listener)
        } catch (_: Exception) {}
    }

    private fun startNsdDiscovery(context: Context) {
        try {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    if (!service.serviceType.contains("_jkparty")) return
                    @Suppress("DEPRECATION")
                    nsd.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val ip = resolved.host?.hostAddress ?: return
                            val port = resolved.port
                            if (port <= 0) return
                            val rawName = resolved.serviceName.removePrefix("JKParty_")
                            val rId = rawName.substringAfterLast('_', rawName)
                            if (rId == hostRoomId) return
                            val hName = rawName.substringBeforeLast('_', rawName).ifBlank { "Host" }
                            discoveredMap[rId] = DiscoveredRoom(
                                roomId = rId,
                                hostName = hName,
                                ip = ip,
                                port = port,
                                listenerCount = 1,
                                lastSeenMs = System.currentTimeMillis()
                            )
                            pruneAndEmitRooms()
                        }
                    })
                }
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            nsdDiscoveryListener = listener
            nsd.discoverServices(NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {}
    }

    private fun stopNsdDiscovery(context: Context) {
        val listener = nsdDiscoveryListener ?: return
        nsdDiscoveryListener = null
        try {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            nsd?.stopServiceDiscovery(listener)
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun sendJsonLine(writer: BufferedWriter, json: JSONObject): Boolean {
        return try {
            writer.write(json.toString())
            writer.write("\n")
            writer.flush()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun parseByteRange(rangeHeader: String?, totalLen: Long): Triple<Long, Long, Boolean> {
        if (rangeHeader.isNullOrBlank() || !rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            return Triple(0L, (totalLen - 1).coerceAtLeast(0L), false)
        }
        val spec = rangeHeader.substringAfter("bytes=").substringBefore(',').trim()
        val start = spec.substringBefore('-').toLongOrNull() ?: 0L
        val end = spec.substringAfter('-').toLongOrNull() ?: (totalLen - 1)
        val clampedStart = start.coerceIn(0L, (totalLen - 1).coerceAtLeast(0L))
        val clampedEnd = end.coerceIn(clampedStart, (totalLen - 1).coerceAtLeast(clampedStart))
        return Triple(clampedStart, clampedEnd, true)
    }

    private fun guessMimeType(path: String): String {
        return when (path.substringAfterLast('.', "").lowercase()) {
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg", "opus" -> "audio/ogg"
            "m4a", "aac" -> "audio/mp4"
            else -> "audio/mpeg"
        }
    }

    private fun writeHttpError(out: OutputStream, code: Int, msg: String) {
        try {
            val body = msg.toByteArray(Charsets.UTF_8)
            val resp = "HTTP/1.1 $code $msg\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.write(body)
            out.flush()
        } catch (_: Exception) {}
    }

    private fun readLineCrLf(input: InputStream): String? {
        val sb = StringBuilder()
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            b = input.read()
        }
        return sb.toString()
    }

    private fun findBestLocalIpv4(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val isHotspotOrWifi = iface.name.startsWith("wlan") || iface.name.startsWith("ap") || iface.name.startsWith("swlan")
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isHotspotOrWifi) return ip
                        if (fallback == null) fallback = ip
                    }
                }
            }
            fallback
        } catch (_: Exception) {
            null
        }
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val list = linkedSetOf<InetAddress>()
        try {
            list.add(InetAddress.getByName("255.255.255.255"))
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return list.toList()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    ia.broadcast?.let { list.add(it) }
                }
            }
        } catch (_: Exception) {}
        return list.toList()
    }

    private fun acquireWifiLock(context: Context) {
        try {
            if (wifiLock?.isHeld == true) return
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "JKMediaPlayer:PlayParty").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
        wifiLock = null
    }
}
