/* Copyright (C) 2026 nueex & Manunu-ai. SPDX-License-Identifier: GPL-3.0-or-later */
package com.nueex.psmtp

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class LocalPkgActivity : Activity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(AppLanguage.wrap(base))

    private companion object {
        const val PICK_PKG = 41
        const val REQ_NOTIFICATIONS = 42
        const val REQ_SCAN_QR = 43
    }

    private lateinit var d: Design
    private val prefs by lazy { getSharedPreferences("local_pkg_sender", MODE_PRIVATE) }
    private val pairPrefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val uiPrefs by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    private var selectedUri: Uri? = null
    private var selectedName = ""
    private var pendingStart = false
    private var pairingBusy = false
    private var pushingUrl = false
    private var pairedConsoleIp = ""
    private var pairStatusText = ""
    private var pairErrorText = ""

    private lateinit var fileLabel: TextView
    private lateinit var statusBadge: TextView
    private lateinit var urlLabel: TextView
    private lateinit var altIpsBox: LinearLayout
    private lateinit var statsLabel: TextView
    private lateinit var errorLabel: TextView
    private lateinit var startStopBtn: TextView
    private lateinit var batteryCard: LinearLayout
    private lateinit var copyBtn: TextView
    private lateinit var pairBadge: TextView
    private lateinit var pairInfoLabel: TextView
    private lateinit var pairErrorLabel: TextView
    private lateinit var scanQrBtn: TextView
    private lateinit var pushUrlBtn: TextView

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val themePref = uiPrefs.getString("theme", "System") ?: "System"
        val dark = when (themePref) {
            "Dark" -> true
            "Light" -> false
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        d = Design(this, dark)
        val savedUri = prefs.getString("last_uri", "").orEmpty()
        val savedName = prefs.getString("last_name", "").orEmpty()
        if (savedUri.isNotEmpty()) {
            selectedUri = runCatching { Uri.parse(savedUri) }.getOrNull()
            selectedName = savedName
        }
        val active = LocalPkgService.snapshot
        if (active.running && active.uriString.isNotEmpty()) {
            selectedUri = runCatching { Uri.parse(active.uriString) }.getOrNull()
            selectedName = active.displayName
        }
        loadSavedPair()
        buildUi()
        val filter = IntentFilter(LocalPkgService.STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, filter)
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(receiver) }
        super.onDestroy()
    }

    private fun buildUi() = with(d) {
        val root = frame().apply { setBackgroundColor(d.background) }
        val scroll = ScrollView(this@LocalPkgActivity)
        val body = column().apply { padding(20, 48, 20, 32) }
        scroll.addView(body)
        root.addView(scroll)

        // Header
        val header = row()
        header.add(iconButton("left", 24, "Volver") { finish() }, 44, 44)
        header.add(text("Servir PKG a PS4", 24, 700).apply { padding(8, 0, 0, 0) }, 0, -2, 1f)
        body.add(header)
        body.space(18)

        // Battery warning card (crucial for TECNO HiOS / Android 16)
        batteryCard = column().apply {
            background = round(0xff9b2226.toInt(), 16)
            padding(16, 14, 16, 14)
            add(text("Desactivar ahorro de batería", 17, 700, Color.WHITE))
            space(4)
            add(text("Evita que HiOS/Android 16 cierre el servidor HTTP cuando apagues la pantalla.", 14, 400, 0xffffe5e5.toInt()))
            space(10)
            add(pill("Permitir segundo plano", 15, Color.WHITE, 0xff9b2226.toInt(), 700) { requestBatteryExemption() }, -2, 38)
        }
        body.add(batteryCard)
        body.space(12)

        // Selected file card
        val fileCard = column().apply {
            background = round(card, 18)
            padding(18, 16, 18, 16)
            add(text("ARCHIVO PKG (1 A LA VEZ)", 12, 700, muted))
            space(6)
            fileLabel = text("Ningún archivo seleccionado", 17, 650)
            add(fileLabel)
            space(12)
            add(pill("Elegir .pkg del teléfono", 16, elevated, ink, 650) { pickPkg() }, -1, 46)
        }
        body.add(fileCard)
        body.space(14)

        // Server status & short URL card
        val serverCard = column().apply {
            background = round(card, 18)
            padding(18, 16, 18, 16)
            val statusRow = row()
            statusRow.add(text("SERVIDOR HTTP RANGE (206)", 12, 700, muted), 0, -2, 1f)
            statusBadge = text("DETENIDO", 12, 700, muted)
            statusRow.add(statusBadge)
            add(statusRow)
            space(12)
            urlLabel = text("http://<IP-HOTSPOT>:8080/p.pkg", 20, 700, ink).apply {
                setTextIsSelectable(true)
            }
            add(urlLabel)
            space(10)
            altIpsBox = column()
            add(altIpsBox)
            space(10)
            copyBtn = pill("Copiar URL corta", 15, elevated, ink, 650) { copyUrl() }
            add(copyBtn, -1, 42)
            space(12)
            statsLabel = text("Selecciona un .pkg e inicia el servidor.", 14, 400, subtle)
            add(statsLabel)
            errorLabel = text("", 14, 600, 0xffe53935.toInt()).apply { visibility = View.GONE }
            space(6)
            add(errorLabel)
            space(14)
            startStopBtn = pill("Iniciar servidor", 17, button, onButton, 700) { toggleServer() }
            add(startStopBtn, -1, 50)
        }
        body.add(serverCard)
        body.space(14)

        // QR pairing & 1-tap push card (eliminates typing IPs on PS4)
        val pairCard = column().apply {
            background = round(card, 18)
            padding(18, 16, 18, 16)
            val pRow = row()
            pRow.add(text("ENLACE QR CON PS4 (CERO TECLEO)", 12, 700, muted), 0, -2, 1f)
            pairBadge = text("SIN ENLAZAR", 12, 700, muted)
            pRow.add(pairBadge)
            add(pRow)
            space(8)
            pairInfoLabel = text("Escanea el QR de PS MTP Explorer Next (Settings → Download Mode → Wireless) una sola vez.", 14, 400, subtle)
            add(pairInfoLabel)
            pairErrorLabel = text("", 13, 600, 0xffe53935.toInt()).apply { visibility = View.GONE }
            space(4)
            add(pairErrorLabel)
            space(12)
            scanQrBtn = pill("Escanear QR de PS4", 15, elevated, ink, 650) { launchQrScan() }
            add(scanQrBtn, -1, 44)
            space(8)
            pushUrlBtn = pill("Enviar URL a PS4 ahora", 16, button, onButton, 700) { pushUrlToPs4() }
            add(pushUrlBtn, -1, 48)
        }
        body.add(pairCard)
        body.space(14)

        // 3-step quick instructions
        val guide = column().apply {
            background = round(card, 18)
            padding(18, 16, 18, 16)
            add(text("Pasos en PS4", 16, 700))
            space(6)
            add(text("1. Enciende el Hotspot del teléfono (puedes apagar los datos móviles) y conecta la PS4.", 14, 400, subtle))
            space(4)
            add(text("2. Elige el .pkg arriba e inicia el servidor.", 14, 400, subtle))
            space(4)
            add(text("3. En PS MTP Explorer Next activa Wireless en Settings y escanea el QR aquí (o pulsa Enviar URL a PS4 si ya está enlazada). Confirma con X en el televisor.", 14, 400, subtle))
        }
        body.add(guide)

        setContentView(root)
    }

    private fun pickPkg() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        runCatching { startActivityForResult(intent, PICK_PKG) }
            .onFailure { Toast.makeText(this, "No se pudo abrir el selector de archivos.", Toast.LENGTH_LONG).show() }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_PKG && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val name = queryName(uri).ifBlank { "package.pkg" }
            selectedUri = uri
            selectedName = name
            prefs.edit().putString("last_uri", uri.toString()).putString("last_name", name).apply()
            if (LocalPkgService.snapshot.running) {
                LocalPkgService.stop(this)
            }
            refreshUi()
        } else if (requestCode == REQ_SCAN_QR && resultCode == RESULT_OK) {
            val qrValue = data?.getStringExtra("pairing").orEmpty()
            val pair = WirelessPair.fromQr(qrValue, ::localAddress)
            if (pair == null) {
                pairErrorText = "Código QR inválido. Asegúrate de escanear el QR de PS MTP Explorer Next."
                refreshUi()
                return
            }
            pairFromQr(pair)
        }
    }

    private fun loadSavedPair() {
        val active = WirelessPair.active
        if (active != null) {
            pairedConsoleIp = active.address.hostAddress.orEmpty()
            return
        }
        val ip = pairPrefs.getString("last_console", "").orEmpty()
        val sealed = pairPrefs.getString("wireless_credentials", "").orEmpty()
        if (ip.isEmpty() || sealed.isEmpty()) return
        val addr = localAddress(ip) ?: return
        val restored = runCatching { WirelessPair.restore(addr, sealed) }.getOrNull() ?: return
        WirelessPair.active = restored
        pairedConsoleIp = ip
    }

    private fun launchQrScan() {
        pairErrorText = ""
        startActivityForResult(Intent(this, QrScanActivity::class.java), REQ_SCAN_QR)
    }

    private fun pairFromQr(pair: WirelessPair) {
        pairingBusy = true
        pairErrorText = ""
        pairStatusText = "Verificando enlace con ${pair.address.hostAddress}..."
        refreshUi()
        Thread({
            val err = runCatching { pair.probe() }.exceptionOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                pairingBusy = false
                if (err != null) {
                    pairStatusText = ""
                    pairErrorText = err.message ?: "No se pudo conectar con la PS4. Mantén Wireless activo."
                    refreshUi()
                    return@runOnUiThread
                }
                WirelessPair.active = pair
                pairedConsoleIp = pair.address.hostAddress.orEmpty()
                val sealed = runCatching { pair.sealedCredentials() }.getOrNull()
                pairPrefs.edit()
                    .putString("transfer_mode", "wireless")
                    .putString("last_console", pairedConsoleIp)
                    .putString("wireless_credentials", sealed)
                    .apply()
                pairStatusText = "Enlazada con PS4 ($pairedConsoleIp)."
                pairErrorText = ""
                refreshUi()
                // Cero fricción: si el servidor HTTP ya está corriendo, envía la URL al instante
                if (LocalPkgService.snapshot.running) {
                    pushUrlToPs4()
                }
            }
        }, "LocalPkg-QrPair").start()
    }

    private fun bestUrlForConsole(consoleIp: String, s: LocalPkgSnapshot): String {
        val candidates = if (s.ips.isNotEmpty()) s.ips else HotspotIp.candidates()
        val prefix = consoleIp.substringBeforeLast('.', "")
        val matched = if (prefix.isNotEmpty()) candidates.firstOrNull { it.ip.startsWith("$prefix.") } else null
        val chosen = matched?.ip ?: s.selectedIp.ifEmpty { candidates.firstOrNull()?.ip.orEmpty() }
        if (chosen.isNotEmpty() && chosen != s.selectedIp && s.running) {
            LocalPkgService.selectIp(this, chosen)
        }
        return if (chosen.isNotEmpty()) "http://$chosen:${s.port}${LocalPkgServer.SHORT_PATH}" else s.shortUrl
    }

    private fun pushUrlToPs4() {
        val s = LocalPkgService.snapshot
        if (!s.running) {
            pairErrorText = "Inicia primero el servidor HTTP."
            refreshUi()
            return
        }
        val pair = WirelessPair.active
        if (pair == null) {
            launchQrScan()
            return
        }
        val targetUrl = bestUrlForConsole(pair.address.hostAddress.orEmpty(), s)
        if (targetUrl.isEmpty()) {
            pairErrorText = "No se detectó IP local (activa el Hotspot)."
            refreshUi()
            return
        }
        pushingUrl = true
        pairErrorText = ""
        pairStatusText = "Enviando $targetUrl a ${pair.address.hostAddress}..."
        refreshUi()
        Thread({
            val err = runCatching { pair.pushBgftUrl(targetUrl, s.displayName) }.exceptionOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                pushingUrl = false
                if (err != null) {
                    pairStatusText = ""
                    pairErrorText = err.message ?: "No se pudo enviar la URL a la PS4."
                } else {
                    pairErrorText = ""
                    pairStatusText = "URL enviada (${pair.address.hostAddress}). Pulsa X en la PS4 para iniciar BGFT."
                    Toast.makeText(this, "URL enviada a la PS4. Confirma con X.", Toast.LENGTH_LONG).show()
                }
                refreshUi()
            }
        }, "LocalPkg-PushUrl").start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS && pendingStart) {
            pendingStart = false
            startServerNow()
        }
    }

    private fun toggleServer() {
        if (LocalPkgService.snapshot.running) {
            LocalPkgService.stop(this)
            return
        }
        if (selectedUri == null) {
            pickPkg()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStart = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            return
        }
        startServerNow()
    }

    private fun startServerNow() {
        val uri = selectedUri ?: return
        val name = selectedName.ifBlank { "package.pkg" }
        LocalPkgService.start(this, uri, name)
        refreshUi()
    }

    private fun copyUrl() {
        val url = LocalPkgService.snapshot.shortUrl
        if (url.isEmpty()) {
            Toast.makeText(this, "Inicia el servidor primero.", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("PKG URL", url))
        Toast.makeText(this, "URL copiada: $url", Toast.LENGTH_SHORT).show()
    }

    private fun requestBatteryExemption() {
        val req = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null))
        if (runCatching { startActivity(req) }.isFailure) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun refreshUi() = with(d) {
        val restricted = !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        batteryCard.visibility = if (restricted) View.VISIBLE else View.GONE

        val s = LocalPkgService.snapshot
        val displayFile = if (s.running && s.displayName.isNotEmpty()) s.displayName else selectedName
        fileLabel.text = when {
            displayFile.isNotEmpty() && s.pkgSize > 0 && s.running -> "$displayFile (${displayBytes(s.pkgSize)})"
            displayFile.isNotEmpty() -> displayFile
            else -> "Ningún archivo seleccionado"
        }

        val liveIps = if (s.running && s.ips.isNotEmpty()) s.ips else HotspotIp.candidates()
        val displayIp = if (s.running && s.selectedIp.isNotEmpty()) s.selectedIp else liveIps.firstOrNull()?.ip.orEmpty()
        val port = if (s.running) s.port else 8080
        val url = if (displayIp.isNotEmpty()) "http://$displayIp:$port${LocalPkgServer.SHORT_PATH}" else "Activa Hotspot o Wi-Fi"

        statusBadge.text = if (s.running) "ACTIVO" else "DETENIDO"
        statusBadge.setTextColor(if (s.running) 0xff2e7d32.toInt() else muted)
        urlLabel.text = url
        copyBtn.isEnabled = s.running && s.shortUrl.isNotEmpty()
        copyBtn.alpha = if (copyBtn.isEnabled) 1f else 0.5f

        altIpsBox.removeAllViews()
        if (liveIps.size > 1) {
            altIpsBox.add(text("Interfaces detectadas (toca para cambiar):", 12, 600, muted))
            liveIps.forEach { cand ->
                val tag = if (cand.isHotspotLikely) "Hotspot" else cand.interfaceName
                val item = text("• ${cand.ip}  ($tag)", 13, if (cand.ip == displayIp) 700 else 400, if (cand.ip == displayIp) ink else subtle).apply {
                    padding(0, 4, 0, 4)
                    tap(radius = 8) { if (s.running) LocalPkgService.selectIp(this@LocalPkgActivity, cand.ip) }
                }
                altIpsBox.add(item)
            }
        }

        if (s.running) {
            val client = s.lastClientIp.ifEmpty { "—" }
            val range = s.lastRange.ifEmpty { "—" }
            val readTxt = if (s.readSpeedBps > 0) "${displayBytes(s.readSpeedBps)}/s" else "—"
            val writeTxt = if (s.writeSpeedBps > 0) "${displayBytes(s.writeSpeedBps)}/s" else "—"
            val avgTxt = if (s.avgReqBytes > 0) displayBytes(s.avgReqBytes) else "—"
            val diag = when {
                s.speedBps > 0 && s.writeSpeedBps in 1..(6L * 1024 * 1024) && s.readSpeedBps >= 20L * 1024 * 1024 ->
                    "\nDiagnóstico: Cuello en Red/Wi-Fi (prueba Hotspot 5 GHz o router)."
                s.speedBps > 0 && s.readSpeedBps in 1..(10L * 1024 * 1024) ->
                    "\nDiagnóstico: Cuello en lectura del teléfono (${s.sourceMode})."
                else -> ""
            }
            statsLabel.text = "Enviado: ${displayBytes(s.bytesServed)}  ·  Total: ${displayBytes(s.speedBps)}/s\n" +
                "Disco (read): $readTxt  ·  Red (write): $writeTxt\n" +
                "Req: ${s.totalRequests} (prom $avgTxt)  ·  Keep-Alive: ${s.keepAliveHits}  ·  Fuente: ${s.sourceMode}\n" +
                "Activas: ${s.activeConnections}  ·  PS4: $client  ·  Buffer: 1 MiB ×2\n" +
                "Último rango: $range$diag"
            startStopBtn.text = "Detener servidor"
            startStopBtn.background = round(0xffb71c1c.toInt(), 64)
            startStopBtn.setTextColor(Color.WHITE)
        } else {
            statsLabel.text = if (selectedUri != null) "Listo para iniciar. Usa la URL corta en la PS4." else "Elige un .pkg de tu teléfono para empezar."
            startStopBtn.text = "Iniciar servidor"
            startStopBtn.background = round(button, 64)
            startStopBtn.setTextColor(onButton)
        }

        if (s.error.isNotEmpty()) {
            errorLabel.text = s.error
            errorLabel.visibility = View.VISIBLE
        } else {
            errorLabel.visibility = View.GONE
        }

        val activePair = WirelessPair.active
        val isPaired = activePair != null
        val consoleIp = activePair?.address?.hostAddress.orEmpty().ifEmpty { pairedConsoleIp }
        pairBadge.text = when {
            pairingBusy -> "ENLAZANDO..."
            pushingUrl -> "ENVIANDO..."
            isPaired -> "ENLAZADA"
            else -> "SIN ENLAZAR"
        }
        pairBadge.setTextColor(when {
            pairingBusy || pushingUrl -> 0xffef6c00.toInt()
            isPaired -> 0xff2e7d32.toInt()
            else -> muted
        })
        pairInfoLabel.text = when {
            pairStatusText.isNotEmpty() -> pairStatusText
            isPaired -> "PS4 enlazada: $consoleIp. Pulsa 'Enviar URL a PS4 ahora' para abrir la confirmación en el televisor sin escribir nada."
            else -> "Escanea el QR de PS MTP Explorer Next (Settings → Download Mode → Wireless) una sola vez."
        }
        if (pairErrorText.isNotEmpty()) {
            pairErrorLabel.text = pairErrorText
            pairErrorLabel.visibility = View.VISIBLE
        } else {
            pairErrorLabel.visibility = View.GONE
        }
        scanQrBtn.isEnabled = !pairingBusy && !pushingUrl
        scanQrBtn.alpha = if (scanQrBtn.isEnabled) 1f else 0.5f
        scanQrBtn.text = if (isPaired) "Re-escanear QR de PS4" else "Escanear QR de PS4"
        pushUrlBtn.isEnabled = s.running && !pairingBusy && !pushingUrl
        pushUrlBtn.alpha = if (pushUrlBtn.isEnabled) 1f else 0.5f
        pushUrlBtn.text = when {
            pushingUrl -> "Enviando URL..."
            !isPaired -> "Escanear QR y enviar URL"
            else -> "Enviar URL a PS4 ahora"
        }
    }

    private fun queryName(uri: Uri): String {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0).orEmpty()
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    }
}
