/* Copyright (C) 2026 nueex & Manunu-ai. SPDX-License-Identifier: GPL-3.0-or-later */
package com.nueex.psmtp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock

internal data class LocalPkgSnapshot(
    val running: Boolean = false,
    val displayName: String = "",
    val uriString: String = "",
    val pkgSize: Long = 0,
    val port: Int = 8080,
    val ips: List<NetworkCandidate> = emptyList(),
    val selectedIp: String = "",
    val bytesServed: Long = 0,
    val speedBps: Long = 0,
    val readSpeedBps: Long = 0,
    val writeSpeedBps: Long = 0,
    val totalRequests: Int = 0,
    val keepAliveHits: Int = 0,
    val avgReqBytes: Long = 0,
    val sourceMode: String = "SAF",
    val activeConnections: Int = 0,
    val lastClientIp: String = "",
    val lastRange: String = "",
    val error: String = ""
) {
    val shortUrl: String
        get() = if (selectedIp.isNotEmpty()) "http://$selectedIp:$port${LocalPkgServer.SHORT_PATH}" else ""
}

class LocalPkgService : Service() {
    internal companion object {
        const val ACTION_START = "com.manunu.jetbirdnext.LOCAL_PKG_START"
        const val ACTION_STOP = "com.manunu.jetbirdnext.LOCAL_PKG_STOP"
        const val ACTION_SELECT_IP = "com.manunu.jetbirdnext.LOCAL_PKG_SELECT_IP"
        const val STATE_CHANGED = "com.manunu.jetbirdnext.LOCAL_PKG_STATE"
        private const val CHANNEL = "local_pkg_server"
        private const val NOTIFICATION_ID = 77

        @Volatile var snapshot: LocalPkgSnapshot = LocalPkgSnapshot()
            private set

        fun start(context: Context, uri: Uri, displayName: String) {
            val intent = Intent(context, LocalPkgService::class.java)
                .setAction(ACTION_START)
                .putExtra("uri", uri.toString())
                .putExtra("name", displayName)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, LocalPkgService::class.java).setAction(ACTION_STOP))
        }

        fun selectIp(context: Context, ip: String) {
            context.startService(Intent(context, LocalPkgService::class.java).setAction(ACTION_SELECT_IP).putExtra("ip", ip))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val notificationIcon by lazy {
        Icon.createWithResource(this, resources.getIdentifier("jetbird_notification", "drawable", packageName))
    }
    private var server: LocalPkgServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastSampleMs = 0L
    private var lastSampleBytes = 0L
    private var lastReadBytes = 0L
    private var lastReadNs = 0L
    private var lastWriteBytes = 0L
    private var lastWriteNs = 0L
    private var lastWakeMs = 0L
    private var selectedIpOverride = ""
    private var foreground = false
    private var lastNotifiedAt = 0L
    @Volatile private var lastBroadcastAt = 0L

    private val ticker = object : Runnable {
        override fun run() {
            val srv = server ?: return
            val now = SystemClock.elapsedRealtime()
            val m = srv.metrics()
            val dt = (now - lastSampleMs).coerceAtLeast(1L)
            val speed = if (lastSampleMs == 0L) 0L else (((m.bytesServed - lastSampleBytes).coerceAtLeast(0L) * 1000L) / dt)
            val dReadB = (m.readBytesTotal - lastReadBytes).coerceAtLeast(0L)
            val dReadNs = (m.readNsTotal - lastReadNs).coerceAtLeast(0L)
            val readSpeed = if (dReadNs > 0L) ((dReadB * 1_000_000_000L) / dReadNs) else 0L
            val dWriteB = (m.writeBytesTotal - lastWriteBytes).coerceAtLeast(0L)
            val dWriteNs = (m.writeNsTotal - lastWriteNs).coerceAtLeast(0L)
            val writeSpeed = if (dWriteNs > 0L) ((dWriteB * 1_000_000_000L) / dWriteNs) else 0L
            lastSampleMs = now
            lastSampleBytes = m.bytesServed
            lastReadBytes = m.readBytesTotal
            lastReadNs = m.readNsTotal
            lastWriteBytes = m.writeBytesTotal
            lastWriteNs = m.writeNsTotal
            if (now - lastWakeMs >= 60_000L) renewWake(now)
            val ips = HotspotIp.candidates()
            val ip = when {
                selectedIpOverride.isNotEmpty() && ips.any { it.ip == selectedIpOverride } -> selectedIpOverride
                ips.isNotEmpty() -> ips.first().ip
                else -> "127.0.0.1"
            }
            snapshot = snapshot.copy(
                running = true,
                ips = ips,
                selectedIp = ip,
                bytesServed = m.bytesServed,
                speedBps = speed,
                readSpeedBps = readSpeed,
                writeSpeedBps = writeSpeed,
                totalRequests = m.totalRequests,
                keepAliveHits = m.keepAliveHits,
                avgReqBytes = m.avgReqBytes,
                sourceMode = m.sourceMode,
                activeConnections = m.activeConnections,
                lastClientIp = m.lastClientIp,
                lastRange = m.lastRange,
                error = m.lastError
            )
            if (now - lastNotifiedAt >= 1000L) {
                lastNotifiedAt = now
                if (notifications.areNotificationsEnabled()) {
                    notifications.notify(NOTIFICATION_ID, buildNotification(snapshot))
                }
            }
            broadcast()
            main.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Servidor PKG Local (BGFT)", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val uriText = intent.getStringExtra("uri").orEmpty()
                val name = intent.getStringExtra("name").orEmpty().ifBlank { "package.pkg" }
                if (uriText.isNotEmpty()) beginServing(Uri.parse(uriText), name)
            }
            ACTION_SELECT_IP -> {
                selectedIpOverride = intent.getStringExtra("ip").orEmpty()
                if (server != null) {
                    snapshot = snapshot.copy(selectedIp = selectedIpOverride)
                    if (notifications.areNotificationsEnabled()) {
                        notifications.notify(NOTIFICATION_ID, buildNotification(snapshot))
                    }
                    broadcast()
                }
            }
            ACTION_STOP -> stopServing()
            else -> if (server == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun beginServing(uri: Uri, displayName: String) {
        stopServerOnly()
        selectedIpOverride = ""
        val opening = LocalPkgSnapshot(
            running = false,
            displayName = displayName,
            uriString = uri.toString(),
            ips = HotspotIp.candidates(),
            selectedIp = HotspotIp.bestIp()
        )
        snapshot = opening
        try {
            startForeground(NOTIFICATION_ID, buildNotification(opening), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            foreground = true
        } catch (err: RuntimeException) {
            snapshot = opening.copy(error = "Android bloqueó el servicio en segundo plano: ${err.message}")
            broadcast()
            stopSelf()
            return
        }
        acquireLocks()
        Thread({
            var pfd: ParcelFileDescriptor? = null
            var directFile: java.io.RandomAccessFile? = null
            try {
                // Prefer direct filesystem channel when readable to reduce SAF Binder IPC overhead.
                val directPath = resolveDirectPath(uri)
                val srv = if (directPath != null) {
                    val opened = runCatching { java.io.RandomAccessFile(directPath, "r") }.getOrNull()
                    if (opened != null) {
                        directFile = opened
                        val size = LocalPkgServer.validatePkg(opened.channel)
                        val created = LocalPkgServer(opened, opened.channel, displayName, size, "Directo", preferredPort = 8080) {
                            throttledBroadcast()
                        }
                        directFile = null
                        created
                    } else null
                } else null
                val finalSrv = srv ?: run {
                    pfd = contentResolver.openFileDescriptor(uri, "r")
                        ?: throw IllegalStateException("No se pudo abrir el archivo seleccionado.")
                    val probe = ParcelFileDescriptor.AutoCloseInputStream(pfd!!.dup())
                    val size = probe.use { LocalPkgServer.validatePkg(it.channel) }
                    val created = LocalPkgServer.fromPfd(pfd!!, displayName, size, preferredPort = 8080) {
                        throttledBroadcast()
                    }
                    pfd = null // owned by server now
                    created
                }
                finalSrv.start()
                main.post {
                    if (server != null) {
                        finalSrv.close()
                        return@post
                    }
                    server = finalSrv
                    lastSampleMs = SystemClock.elapsedRealtime()
                    lastSampleBytes = 0L
                    lastReadBytes = 0L
                    lastReadNs = 0L
                    lastWriteBytes = 0L
                    lastWriteNs = 0L
                    lastNotifiedAt = 0L
                    val ips = HotspotIp.candidates()
                    snapshot = LocalPkgSnapshot(
                        running = true,
                        displayName = displayName,
                        uriString = uri.toString(),
                        pkgSize = finalSrv.pkgSize,
                        port = finalSrv.port,
                        ips = ips,
                        selectedIp = ips.firstOrNull()?.ip ?: "127.0.0.1",
                        sourceMode = finalSrv.sourceMode
                    )
                    if (notifications.areNotificationsEnabled()) {
                        notifications.notify(NOTIFICATION_ID, buildNotification(snapshot))
                    }
                    broadcast()
                    main.removeCallbacks(ticker)
                    main.postDelayed(ticker, 1000L)
                }
            } catch (err: Exception) {
                runCatching { directFile?.close() }
                runCatching { pfd?.close() }
                main.post {
                    snapshot = snapshot.copy(running = false, error = err.message ?: "Error iniciando servidor HTTP.")
                    broadcast()
                    stopServing(preserveError = true)
                }
            }
        }, "LocalPkg-Start").start()
    }

    private fun resolveDirectPath(uri: Uri): String? {
        if (uri.scheme == "file") return uri.path
        if (uri.authority == "com.android.externalstorage.documents") {
            val docId = runCatching { android.provider.DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
            if (docId.startsWith("primary:")) {
                val rel = docId.substringAfter("primary:")
                return "/storage/emulated/0/$rel"
            }
        }
        return null
    }

    private fun throttledBroadcast() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBroadcastAt < 250L) return
        lastBroadcastAt = now
        main.post { if (server != null) broadcast() }
    }

    private fun acquireLocks() {
        releaseLocks()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jetbirdnext:localpkg")
            .apply { setReferenceCounted(false) }
        renewWake(SystemClock.elapsedRealtime())
        runCatching {
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wifi?.createWifiLock(mode, "jetbirdnext:localpkg")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun renewWake(now: Long) {
        runCatching { wakeLock?.acquire(180_000L) }
        lastWakeMs = now
    }

    private fun releaseLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun stopServerOnly() {
        main.removeCallbacks(ticker)
        server?.close()
        server = null
    }

    private fun stopServing(preserveError: Boolean = false) {
        stopServerOnly()
        releaseLocks()
        val prevError = if (preserveError) snapshot.error else ""
        snapshot = snapshot.copy(running = false, speedBps = 0, activeConnections = 0, error = prevError)
        broadcast()
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        stopSelf()
    }

    private fun buildNotification(s: LocalPkgSnapshot): Notification {
        val openIntent = Intent(this, LocalPkgActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openPi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = Intent(this, LocalPkgService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        val stopIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
        val title = if (s.running) {
            "Sirviendo PKG · ${displayBytes(s.speedBps)}/s"
        } else {
            "Preparando servidor PKG…"
        }
        val text = if (s.running) {
            "${s.shortUrl} · ${displayBytes(s.bytesServed)} / ${displayBytes(s.pkgSize)}"
        } else {
            s.displayName
        }
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(notificationIcon)
            .setLargeIcon(notificationIcon)
            .setContentIntent(openPi)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText("${s.displayName}\n${s.shortUrl}\n${displayBytes(s.bytesServed)} enviados · ${s.totalRequests} req"))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(stopIcon, "Detener", stopPi).build())
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun broadcast() = sendBroadcast(Intent(STATE_CHANGED).setPackage(packageName))

    override fun onTimeout(startId: Int, fgsType: Int) {
        snapshot = snapshot.copy(error = "Android detuvo el servicio por límite de tiempo.")
        stopServing(preserveError = true)
    }

    override fun onDestroy() {
        stopServerOnly()
        releaseLocks()
        if (snapshot.running) {
            snapshot = snapshot.copy(running = false, speedBps = 0, activeConnections = 0)
            broadcast()
        }
        super.onDestroy()
    }
}
