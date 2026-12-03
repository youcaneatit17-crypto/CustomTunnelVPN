package com.custom.tunnel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class TunnelVpnService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var tunnelJob: Job? = null
    private var networkDebounceJob: Job? = null
    private var vpnInterface: ParcelFileDescriptor? = null
    private var coreProcess: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var ctrlSockName: String? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastConfig: TunnelConfig? = null
    private val sessionToken = AtomicLong(0L)

    @Volatile
    private var activeNetworkHandle: Long = -1L

    private data class TunnelConfig(
        val profileName: String,
        val method: String,
        val payload: String,
        val proxy: String,
        val sni: String,
        val dnsType: String,
        val dns: String,
        val ns: String,
        val pubkey: String,
        val sshHostPort: String,
        val user: String,
        val pass: String,
        val sessions: Int,
        val udpgwPort: String,
        val protocol: String = "SSH",
        val v2rayLink: String = "",
        val v2rayBug: String = "",
        val v2rayHost: String = ""
    )

    companion object {
        @Volatile var isRunning = false
        const val STATE_DISCONNECTED = 0
        const val STATE_CONNECTING = 1
        const val STATE_CONNECTED = 2
        @Volatile var connectionState = STATE_DISCONNECTED
        @Volatile var shouldKeepRunning = false
        var onStateChanged: ((Int) -> Unit)? = null

        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_REFRESH = "ACTION_REFRESH"
        const val ACTION_REBUILD_TUN = "ACTION_REBUILD_TUN"

        fun updateState(newState: Int) {
            connectionState = newState
            isRunning = (newState != STATE_DISCONNECTED)
            onStateChanged?.invoke(newState)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val act = intent?.action
        if (act == null) {
            stopTunnel(userInitiated = false)
            return START_NOT_STICKY
        }
        when (act) {
            ACTION_STOP -> {
                stopTunnel(userInitiated = true)
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> {
                triggerRestartNow("Memulai ulang koneksi...")
                return START_NOT_STICKY
            }
            ACTION_REBUILD_TUN -> {
                if (shouldKeepRunning) {
                    try { vpnInterface?.close() } catch (_: Exception) {}
                    vpnInterface = null
                    triggerRestartNow("Menerapkan ulang aturan Split Tunnel...")
                }
                return START_NOT_STICKY
            }
        }

        if (shouldKeepRunning && connectionState != STATE_DISCONNECTED && tunnelJob?.isActive == true) {
            return START_NOT_STICKY
        }

        val appPrefs = getSharedPreferences("app_settings", MODE_PRIVATE)
        val defaultUdpgw = appPrefs.getString("default_udpgw", "7300") ?: "7300"

        val method = intent?.getStringExtra("method") ?: "SlowDNS"
        val useSlowDns = method.contains("SlowDNS", ignoreCase = true)
        val usePayload = method.contains("Payload", ignoreCase = true)
        val useTls = method.contains("TLS", ignoreCase = true)
        val config = TunnelConfig(
            profileName = intent?.getStringExtra("profileName") ?: "Default",
            method = method,
            payload = if (usePayload) (intent?.getStringExtra("payload") ?: "") else "",
            proxy = if (usePayload) (intent?.getStringExtra("proxy") ?: "") else "",
            sni = if (useTls) (intent?.getStringExtra("sni") ?: "") else "",
            dnsType = intent?.getStringExtra("dnsType") ?: "NULL",
            dns = intent?.getStringExtra("dns") ?: "1.1.1.1",
            ns = if (useSlowDns) (intent?.getStringExtra("ns") ?: "") else "",
            pubkey = if (useSlowDns) (intent?.getStringExtra("pubkey") ?: "") else "",
            sshHostPort = intent?.getStringExtra("sshHostPort") ?: "127.0.0.1:22",
            user = intent?.getStringExtra("user") ?: "",
            pass = intent?.getStringExtra("pass") ?: "",
            sessions = intent?.getIntExtra("sessions", 1) ?: 1,
            udpgwPort = (intent?.getStringExtra("udpgw") ?: "").ifEmpty { defaultUdpgw },
            protocol = intent?.getStringExtra("protocol") ?: "SSH",
            v2rayLink = intent?.getStringExtra("v2rayLink") ?: "",
            v2rayBug = intent?.getStringExtra("v2rayBug") ?: "",
            v2rayHost = intent?.getStringExtra("v2rayHost") ?: ""
        )
        lastConfig = config

        cleanupAllResources()
        val token = sessionToken.incrementAndGet()
        acquireWakeLock()
        startForegroundNotification("Menghubungkan ${config.profileName}...")
        shouldKeepRunning = true
        updateState(STATE_CONNECTING)

        registerNetworkWatcher()
        startSupervisorLoop(config, token)

        return START_NOT_STICKY
    }

    private fun triggerRestartNow(reason: String) {
        if (!shouldKeepRunning) return
        val token = sessionToken.incrementAndGet()
        TunnelLogger.log(reason, "#64B5F6")
        updateState(STATE_CONNECTING)
        tunnelJob?.cancel()
        cleanupCoreProcessOnly()
        lastConfig?.let { startSupervisorLoop(it, token) }
    }

    private fun startSupervisorLoop(config: TunnelConfig, token: Long) {
        tunnelJob?.cancel()
        tunnelJob = serviceScope.launch {
            var attempt = 0
            while (shouldKeepRunning && sessionToken.get() == token && isActive) {
                attempt++
                val autoReconnect = getSharedPreferences("app_settings", MODE_PRIVATE)
                    .getBoolean("auto_reconnect", true)

                if (attempt > 1) {
                    if (!autoReconnect) {
                        TunnelLogger.log("Auto-reconnect nonaktif, VPN dihentikan.", "#EF5350")
                        stopTunnel(userInitiated = false)
                        break
                    }
                    if (sessionToken.get() == token) updateState(STATE_CONNECTING)
                    val backoffMs = if (attempt == 2) 1200L else ((attempt - 1) * 1800L).coerceAtMost(8000L)
                    TunnelLogger.log("Menyambung ulang (#$attempt) dalam ${backoffMs / 1000.0}s...", "#FFB74D")
                    updateNotification("Menyambung ulang (#$attempt)...")
                    delay(backoffMs)
                    if (!shouldKeepRunning || sessionToken.get() != token) break
                }

                while (shouldKeepRunning && sessionToken.get() == token && isActive && !isNetworkAvailable()) {
                    updateNotification("Menunggu jaringan...")
                    delay(1500)
                }
                if (!shouldKeepRunning || sessionToken.get() != token) break

                val sessionCleanExit = runSingleTunnelSession(config, token)
                cleanupCoreProcessOnly()

                if (!shouldKeepRunning || sessionToken.get() != token) break

                if (sessionCleanExit) {
                    attempt = 1
                }
            }
        }
    }

    private suspend fun runSingleTunnelSession(config: TunnelConfig, token: Long): Boolean = coroutineScope {
        fun isTokenValid(): Boolean = shouldKeepRunning && sessionToken.get() == token
        var pingJob: Job? = null
        var logJob: Job? = null
        val sessionBroken = CompletableDeferred<Unit>()
        var wasConnected = false

        try {
            val appPrefs = getSharedPreferences("app_settings", MODE_PRIVATE)
            val keepaliveSec = appPrefs.getInt("ssh_keepalive", 15).coerceIn(2, 30)
            val handshakeTimeoutMs = (appPrefs.getInt("connect_timeout", 45).coerceIn(10, 90)) * 1000L
            val vpnMtu = appPrefs.getInt("vpn_mtu", 1400).coerceIn(1200, 1500)
            val sdMultiLogin = appPrefs.getBoolean("slowdns_multi_login", false)
            val sdSessionsPref = appPrefs.getInt("slowdns_sessions", 1).coerceIn(1, 8)
            val sdKcpWindow = appPrefs.getInt("slowdns_kcp_window", 512).coerceIn(64, 1024)
            val sdAutoCal = appPrefs.getBoolean("slowdns_auto_calibrate", false)
            val sdQnameRaw = appPrefs.getInt("slowdns_qname_limit", 0)
            val sdEdns0Raw = appPrefs.getInt("slowdns_edns0_limit", 0)
            var effQname = if (sdQnameRaw > 0) sdQnameRaw.coerceIn(120, 255) else 0
            var effEdns0 = if (sdEdns0Raw > 0) sdEdns0Raw.coerceIn(512, 1232) else 0
            if (sdAutoCal && config.ns.isNotEmpty()) {
                TunnelLogger.log("[ss] SlowDNS: Mengkalibrasi QNAME dan EDNS0", "#90CAF9")
                withTimeoutOrNull(10000L) {
                    try {
                        val h = config.dns.substringBefore(":").removePrefix("udp://").ifEmpty { "1.1.1.1" }
                        val p = config.dns.substringAfter(":", "53").toIntOrNull() ?: 53
                        val ip = java.net.InetAddress.getByName(h)
                        var maxReply = 0
                        val probes = listOf(
                            Pair(listOf("cloudflare", "com"), 16),
                            Pair(listOf("google", "com"), 16),
                            Pair(listOf("ripe", "net"), 48)
                        )
                        java.net.DatagramSocket().use { sock ->
                            sock.soTimeout = 2000
                            for (attempt in 1..3) {
                                for ((labels, qtype) in probes) {
                                    val txId = java.util.Random().nextInt(0xFFFF)
                                    val baos = java.io.ByteArrayOutputStream()
                                    baos.write((txId ushr 8) and 0xFF)
                                    baos.write(txId and 0xFF)
                                    baos.write(byteArrayOf(0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01))
                                    for (lbl in labels) {
                                        baos.write(lbl.length)
                                        baos.write(lbl.toByteArray(Charsets.US_ASCII))
                                    }
                                    baos.write(0x00)
                                    baos.write(byteArrayOf(0x00, qtype.toByte(), 0x00, 0x01))
                                    baos.write(byteArrayOf(0x00, 0x00, 0x29, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
                                    val pktData = baos.toByteArray()
                                    sock.send(java.net.DatagramPacket(pktData, pktData.size, ip, p))
                                    try {
                                        val rxBuf = ByteArray(4096)
                                        val rxPkt = java.net.DatagramPacket(rxBuf, rxBuf.size)
                                        sock.receive(rxPkt)
                                        if (rxPkt.length > maxReply) {
                                            maxReply = rxPkt.length
                                        }
                                        if (maxReply >= 1200) break
                                    } catch (_: Exception) {}
                                }
                                if (maxReply >= 1200) break
                            }
                        }
                        val calEdns0 = when {
                            maxReply >= 900 -> 4096
                            maxReply in 1..600 -> 512
                            else -> 4096
                        }
                        val calQname = if (calEdns0 >= 1232) 255 else 224
                        if (effEdns0 == 0) effEdns0 = calEdns0
                        if (effQname == 0) effQname = calQname
                        TunnelLogger.log("[ss] SlowDNS: Kalibrasi terverifikasi, QNAME ${effQname} B, EDNS0 ${effEdns0} B", "#81C784")
                        if (maxReply > 0) {
                            TunnelLogger.log("[ss] SlowDNS: Balasan terbesar yang diterima saat kalibrasi ${maxReply} B", "#81C784")
                        }
                    } catch (_: Exception) {}
                }
            }
            val syncedTunMtu = if (config.ns.isNotEmpty() && effEdns0 in 1..600) 576 else vpnMtu
            val effSessions = if (config.ns.isNotEmpty()) sdSessionsPref else 1
            val dns1 = appPrefs.getString("vpn_dns1", "8.8.8.8")?.trim().orEmpty().ifEmpty { "8.8.8.8" }
            val dns2 = appPrefs.getString("vpn_dns2", "1.1.1.1")?.trim().orEmpty().ifEmpty { "1.1.1.1" }

            val nativeDir = applicationInfo.nativeLibraryDir
            val localSocksPort = runCatching { ServerSocket(0).use { it.localPort } }.getOrDefault(1080)
            val now = System.currentTimeMillis()
            val tunSockName = "custom_tunnel_fd_$now"
            val controlSock = "custom_tunnel_ctrl_$now"
            ctrlSockName = controlSock
            val connectedDeferred = CompletableDeferred<Boolean>()

            val isV2Ray = config.protocol.equals("V2Ray", ignoreCase = true)
            val v2UseSlowDns = isV2Ray && config.ns.isNotEmpty() && config.pubkey.isNotEmpty()
            if (isV2Ray) {
                val sessInfo = if (v2UseSlowDns) " ($effSessions sesi)" else ""
                TunnelLogger.log("Profil: ${config.profileName} | Protokol: V2Ray (${config.method})$sessInfo", "#64B5F6")
            } else {
                TunnelLogger.log("Profil: ${config.profileName} | Metode: ${config.method} ($effSessions sesi)", "#64B5F6")
            }

            val coreCmd = if (isV2Ray) {
                val v2BridgePort = if (v2UseSlowDns) runCatching { ServerSocket(0).use { it.localPort } }.getOrDefault(10809) else 0
                val parsed = V2RayConfigBuilder.build(config.v2rayLink, config.v2rayBug, config.v2rayHost, localSocksPort, v2BridgePort)
                val cfgFile = File(cacheDir, "xray_active.json")
                cfgFile.writeText(parsed.fullConfigJson)
                if (v2UseSlowDns) {
                    arrayOf("$nativeDir/libsshcore.so", "-xraybin", "$nativeDir/libxray.so", "-xraycfg", cfgFile.absolutePath,
                        "-v2bridge", "127.0.0.1:$v2BridgePort", "-dnstt", "$nativeDir/libdnstt.so", "-dns", config.dns,
                        "-type", config.dnsType, "-ns", config.ns, "-pubkey", config.pubkey, "-sessions", effSessions.toString(), "-window", sdKcpWindow.toString(), "-qname", effQname.toString(), "-edns0", effEdns0.toString(), "-multilogin=${if (sdMultiLogin) "true" else "false"}",
                        "-tunbin", "$nativeDir/libtun2socks.so", "-tunsock", tunSockName, "-mtu", syncedTunMtu.toString(),
                        "-ctrlsock", controlSock, "-socks", "127.0.0.1:$localSocksPort")
                } else {
                    arrayOf("$nativeDir/libsshcore.so", "-xraybin", "$nativeDir/libxray.so", "-xraycfg", cfgFile.absolutePath, "-tunbin", "$nativeDir/libtun2socks.so", "-tunsock", tunSockName,
                        "-mtu", syncedTunMtu.toString(), "-ctrlsock", controlSock, "-socks", "127.0.0.1:$localSocksPort")
                }
            } else arrayOf(
                "$nativeDir/libsshcore.so",
                "-dnstt", "$nativeDir/libdnstt.so",
                "-tunbin", "$nativeDir/libtun2socks.so",
                "-tunsock", tunSockName,
                    "-mtu", syncedTunMtu.toString(),
                "-ctrlsock", controlSock,
                "-dns", config.dns,
                "-type", config.dnsType,
                "-ns", config.ns,
                "-pubkey", config.pubkey,
                "-payload", config.payload,
                "-proxy", config.proxy,
                "-sni", config.sni,
                "-ssh", config.sshHostPort,
                "-user", config.user,
                "-pass", config.pass,
                "-sessions", config.sessions.toString(),
                "-keepalive", keepaliveSec.toString(),
                "-socks", "127.0.0.1:$localSocksPort"
            )
            val proc = ProcessBuilder(*coreCmd).redirectErrorStream(true).start()
            coreProcess = proc

            logJob = launch {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val msg = line ?: continue
                            if (msg.contains("begin stream ") || msg.contains("end stream ")) continue
                            if (msg == "READY_CONNECTED") {
                                connectedDeferred.complete(true)
                            } else {
                                val lower = msg.lowercase()
                                val color = when {
                                    lower.contains("error") || lower.contains("fatal") || lower.contains("failed") ||
                                        lower.contains("panic") || lower.contains("rejected") || lower.contains("refused") -> "#EF5350"
                                    lower.contains("warn") || lower.contains("timeout") -> "#FFB74D"
                                    else -> "#90CAF9"
                                }
                                TunnelLogger.log(msg, color)
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    if (!connectedDeferred.isCompleted) {
                        connectedDeferred.complete(false)
                    }
                    if (isTokenValid()) {
                        TunnelLogger.log("Sesi core terhenti.", "#EF5350")
                        updateState(STATE_CONNECTING)
                        sessionBroken.complete(Unit)
                    }
                }
            }

            val isConnected = withTimeoutOrNull(handshakeTimeoutMs) { connectedDeferred.await() } ?: false
            if (!isConnected) {
                val protoLabel = if (isV2Ray) "V2Ray (${config.method})" else "SSH/${config.method}"
                throw IllegalStateException("Handshake $protoLabel gagal atau timeout")
            }

            if (!isTokenValid()) return@coroutineScope false
            try { vpnInterface?.close() } catch (_: Exception) {}
            vpnInterface = null

            val pfd = Builder().apply {
                setSession("Custom Tunnel (${config.profileName})")
                setMtu(syncedTunMtu)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) { setMetered(false) }
                addAddress("10.0.0.2", 24)
                addRoute("0.0.0.0", 0)
                addDnsServer(dns1)
                if (dns2 != dns1) addDnsServer(dns2)

                val stPrefs = getSharedPreferences("split_tunnel", MODE_PRIVATE)
                val stMode = stPrefs.getString("mode", "all") ?: "all"
                val stPkgs = stPrefs.getStringSet("packages", emptySet()) ?: emptySet()

                when (stMode) {
                    "exclude" -> {
                        try { addDisallowedApplication(packageName) } catch (_: Exception) {}
                        var count = 0
                        for (pkg in stPkgs) {
                            if (pkg != packageName) {
                                try {
                                    addDisallowedApplication(pkg)
                                    count++
                                } catch (_: Exception) {}
                            }
                        }
                        TunnelLogger.log("Split Tunnel: mengecualikan $count aplikasi.", "#B0BEC5")
                    }
                    "include" -> {
                        var count = 0
                        for (pkg in stPkgs) {
                            if (pkg != packageName) {
                                try {
                                    addAllowedApplication(pkg)
                                    count++
                                } catch (_: Exception) {}
                            }
                        }
                        if (count == 0) {
                            try { addDisallowedApplication(packageName) } catch (_: Exception) {}
                            TunnelLogger.log("Split Tunnel: daftar kosong, seluruh aplikasi lewat VPN.", "#FFB74D")
                        } else {
                            TunnelLogger.log("Split Tunnel: hanya $count aplikasi terpilih lewat VPN.", "#B0BEC5")
                        }
                    }
                    else -> {
                        try { addDisallowedApplication(packageName) } catch (_: Exception) {}
                    }
                }
            }.establish()
                ?.also {
                    if (!isTokenValid()) {
                        try { it.close() } catch (_: Exception) {}
                        return@coroutineScope false
                    }
                    vpnInterface = it
                }
                ?: throw IllegalStateException("Gagal membuat antarmuka TUN Android")

            LocalSocket().use { clientSocket ->
                clientSocket.connect(LocalSocketAddress(tunSockName, LocalSocketAddress.Namespace.ABSTRACT))
                clientSocket.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor))
                clientSocket.outputStream.write(byteArrayOf(1))
                clientSocket.outputStream.flush()
            }

            if (!isTokenValid()) {
                cleanupAllResources()
                return@coroutineScope false
            }
            updateState(STATE_CONNECTED)
            wasConnected = true
            updateNotification("Terhubung • ${config.profileName}")
            TunnelLogger.log("TUN aktif (10.0.0.2/24, MTU $syncedTunMtu) -> SOCKS5 127.0.0.1:$localSocksPort", "#4ADE80")
            if (!isV2Ray) {
                TunnelLogger.log("Relay UDPGW aktif -> 127.0.0.1:${config.udpgwPort.ifEmpty { "7300" }}", "#4ADE80")
            }

            pingJob = launch {
                val socksProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", localSocksPort))
                var failCount = 0
                var lastRxBytes = android.net.TrafficStats.getTotalRxBytes()

                while (isActive && shouldKeepRunning) {
                    val prefs = getSharedPreferences("app_settings", MODE_PRIVATE)
                    val pingMode = prefs.getString("ping_mode", "off") ?: "off"
                    val intervalSec = prefs.getInt("ping_interval", 5).coerceIn(1, 60)
                    val timeoutSec = prefs.getInt("ping_timeout", 8).coerceIn(5, 30)
                    val failThreshold = prefs.getInt("ping_threshold", 4).coerceIn(3, 10)
                    val rawTarget = prefs.getString("ping_target", "1.1.1.1:80") ?: "1.1.1.1:80"

                    delay(intervalSec * 1000L)
                    if (pingMode == "off") {
                        failCount = 0
                        lastRxBytes = android.net.TrafficStats.getTotalRxBytes()
                        continue
                    }

                    val curRxBytes = android.net.TrafficStats.getTotalRxBytes()
                    if (curRxBytes > lastRxBytes + 2048L) {
                        lastRxBytes = curRxBytes
                        failCount = 0
                        continue
                    }
                    lastRxBytes = curRxBytes

                    val pingMethod = (prefs.getString("ping_method", "STUN") ?: "STUN").uppercase()
                    val (targetHost, targetPort) = parsePingTarget(rawTarget, pingMethod)
                    val effectiveTimeoutMs = if (config.ns.isNotEmpty()) maxOf(timeoutSec, 15) * 1000 else timeoutSec * 1000

                    try {
                        val start = System.currentTimeMillis()
                        executeProbe(socksProxy, pingMethod, rawTarget, targetHost, targetPort, effectiveTimeoutMs)
                        val ping = System.currentTimeMillis() - start
                        lastRxBytes = android.net.TrafficStats.getTotalRxBytes()
                        if (failCount > 0) {
                            TunnelLogger.log("Auto Ping [$pingMethod] pulih ($ping ms)", "#4ADE80")
                        } else {
                            TunnelLogger.log("Auto Ping [$pingMethod] ($targetHost:$targetPort): $ping ms", "#81C784")
                        }
                        failCount = 0
                    } catch (_: Exception) {
                        val afterRxBytes = android.net.TrafficStats.getTotalRxBytes()
                        if (afterRxBytes > lastRxBytes + 1024L) {
                            lastRxBytes = afterRxBytes
                            failCount = 0
                            continue
                        }
                        failCount++
                        if (pingMode == "keepalive") {
                            TunnelLogger.log("Auto Ping [$pingMethod] lambat ($targetHost:$targetPort) ($failCount)", "#FFB74D")
                        } else {
                            val resetLimit = if (config.ns.isNotEmpty()) maxOf(failThreshold, 3) else failThreshold
                            TunnelLogger.log("Auto Ping gagal ($failCount/$resetLimit)", "#FFB74D")
                            if (failCount >= resetLimit) {
                                TunnelLogger.log("Ambang kegagalan Auto Ping tercapai, mereset koneksi...", "#EF5350")
                                if (isTokenValid()) updateState(STATE_CONNECTING)
                                sessionBroken.complete(Unit)
                                break
                            }
                        }
                    }
                }
            }

            sessionBroken.await()

        } catch (_: CancellationException) {
        } catch (e: Exception) {
            if (shouldKeepRunning) {
                TunnelLogger.log("Error: ${e.message}", "#EF5350")
            }
        } finally {
            pingJob?.cancel()
            logJob?.cancel()
        }

        wasConnected
    }

    private fun parsePingTarget(raw: String, method: String = "TCP"): Pair<String, Int> {
        val cleaned = raw.trim().removePrefix("https://").removePrefix("http://").substringBefore("/")
        val defPort = when (method.uppercase()) { "STUN" -> 3478; "DNS" -> 53; else -> if (raw.trim().startsWith("https://")) 443 else 80 }
        return if (cleaned.contains(":")) {
            Pair(cleaned.substringBefore(":").ifEmpty { "1.1.1.1" }, cleaned.substringAfter(":").toIntOrNull() ?: defPort)
        } else {
            Pair(cleaned.ifEmpty { "1.1.1.1" }, defPort)
        }
    }

    private fun executeProbe(socksProxy: Proxy, method: String, rawTarget: String, host: String, port: Int, timeoutMs: Int) {
        Socket(socksProxy).use { socket ->
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress.createUnresolved(host, port), timeoutMs)
            when (method.uppercase()) {
                "HTTP" -> {
                    val path = if (rawTarget.contains("://")) {
                        val a = rawTarget.substringAfter("://"); if (a.contains("/")) "/" + a.substringAfter("/") else "/generate_204"
                    } else if (rawTarget.contains("/")) "/" + rawTarget.substringAfter("/") else "/generate_204"
                    socket.outputStream.write("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray())
                    socket.outputStream.flush()
                    val st = BufferedReader(InputStreamReader(socket.inputStream)).readLine() ?: ""
                    if (!st.startsWith("HTTP/1.")) throw java.io.IOException("Bad HTTP")
                }
                "DNS" -> {
                    val q = byteArrayOf(0, 28, 0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 6, 103, 111, 111, 103, 108, 101, 3, 99, 111, 109, 0, 0, 1, 0, 1)
                    socket.outputStream.write(q); socket.outputStream.flush()
                    val resp = ByteArray(14); var r = 0
                    while (r < 4) { val n = socket.inputStream.read(resp, r, resp.size - r); if (n <= 0) throw java.io.IOException("No DNS"); r += n }
                }
                "STUN" -> {
                    val req = byteArrayOf(0, 1, 0, 0, 0x21, 0x12, 0xA4.toByte(), 0x42, 0x53, 0x54, 0x55, 0x4E, 0x50, 0x49, 0x4E, 0x47, 0x30, 0x31, 0x30, 0x32)
                    socket.outputStream.write(req); socket.outputStream.flush()
                    val hdr = ByteArray(20); var r = 0
                    while (r < 20) { val n = socket.inputStream.read(hdr, r, 20 - r); if (n <= 0) throw java.io.IOException("No STUN"); r += n }
                    if (hdr[0] != 1.toByte() || hdr[1] != 1.toByte()) throw java.io.IOException("Bad STUN")
                }
            }
        }
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        } catch (_: Exception) {
            true
        }
    }

    private fun sendCtrlRefresh(): Boolean {
        val sock = ctrlSockName ?: return false
        return try {
            android.net.LocalSocket().use { s ->
                s.connect(android.net.LocalSocketAddress(sock, android.net.LocalSocketAddress.Namespace.ABSTRACT))
                s.soTimeout = 1500
                s.outputStream.write("REFRESH\n".toByteArray(Charsets.UTF_8))
                s.outputStream.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun registerNetworkWatcher() {
        try {
            unregisterNetworkWatcher()
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            activeNetworkHandle = cm.activeNetwork?.networkHandle ?: -1L
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val newHandle = network.networkHandle
                    if (activeNetworkHandle == newHandle) return
                    val hadNetwork = activeNetworkHandle != -1L
                    activeNetworkHandle = newHandle
                    if (!hadNetwork) return
                    networkDebounceJob?.cancel()
                    networkDebounceJob = serviceScope.launch {
                        delay(1500)
                        if (shouldKeepRunning && isNetworkAvailable()) {
                            if (sendCtrlRefresh()) {
                                TunnelLogger.log("Jaringan berubah, menyegarkan sesi tanpa putus VPN...", "#4ADE80")
                            } else {
                                triggerRestartNow("Jaringan berubah, menyambung ulang...")
                            }
                        }
                    }
                }

                override fun onLost(network: Network) {
                    if (network.networkHandle == activeNetworkHandle) {
                        activeNetworkHandle = -1L
                    }
                    networkDebounceJob?.cancel()
                    networkDebounceJob = serviceScope.launch {
                        delay(1500)
                        if (shouldKeepRunning && !isNetworkAvailable()) {
                            triggerRestartNow("Jaringan terputus, menunggu koneksi...")
                        }
                    }
                }
            }
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkWatcher() {
        networkDebounceJob?.cancel()
        networkDebounceJob = null
        try {
            networkCallback?.let {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
            }
        } catch (_: Exception) {}
        networkCallback = null
    }

    @Synchronized
    private fun cleanupCoreProcessOnly() {
        ctrlSockName = null
        val proc = coreProcess
        coreProcess = null
        if (proc != null) {
            try {
                try {
                    val pidField = proc.javaClass.getDeclaredField("pid").apply { isAccessible = true }
                    val parentPid = pidField.getInt(proc)
                    java.io.File("/proc").listFiles()?.forEach { dir ->
                        val childPid = dir.name.toIntOrNull() ?: return@forEach
                        val statFile = java.io.File(dir, "stat")
                        if (statFile.exists()) {
                            val stat = statFile.readText()
                            val ppid = stat.substringAfterLast(") ").split(" ").getOrNull(1)?.toIntOrNull()
                            if (ppid == parentPid) {
                                android.os.Process.killProcess(childPid)
                            }
                        }
                    }
                } catch (_: Exception) {}
                proc.destroy()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (!proc.waitFor(350, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                    }
                } else {
                    proc.destroyForcibly()
                }
            } catch (_: Exception) {}
        }
    }

    private fun cleanupAllResources() {
        cleanupCoreProcessOnly()
        try { vpnInterface?.close() } catch (_: Exception) {}
        vpnInterface = null
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CustomTunnel::VpnWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun stopTunnel(userInitiated: Boolean = true) {
        val wasActive = shouldKeepRunning || isRunning || connectionState != STATE_DISCONNECTED
        sessionToken.incrementAndGet()
        shouldKeepRunning = false
        updateState(STATE_DISCONNECTED)

        unregisterNetworkWatcher()
        tunnelJob?.cancel()
        cleanupAllResources()
        releaseWakeLock()

        if (userInitiated && wasActive) {
            TunnelLogger.log("Koneksi VPN dihentikan.", "#EF5350")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        TunnelLogger.log("Izin VPN dicabut sistem.", "#EF5350")
        stopTunnel(userInitiated = true)
        super.onRevoke()
    }

    private fun startForegroundNotification(statusText: String) {
        val channelId = "custom_tunnel_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Custom Tunnel Service", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Custom Tunnel")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOnlyAlertOnce(true)
            .build()
        startForeground(1, notification)
    }

    private fun updateNotification(statusText: String) {
        try {
            val channelId = "custom_tunnel_channel"
            val notification = NotificationCompat.Builder(this, channelId)
                .setContentTitle("Custom Tunnel")
                .setContentText(statusText)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOnlyAlertOnce(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(1, notification)
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        stopTunnel(userInitiated = false)
        serviceScope.cancel()
        super.onDestroy()
    }
}
