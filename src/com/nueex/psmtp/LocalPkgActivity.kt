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
    }

    private lateinit var d: Design
    private val prefs by lazy { getSharedPreferences("local_pkg_sender", MODE_PRIVATE) }
    private val uiPrefs by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    private var selectedUri: Uri? = null
    private var selectedName = ""
    private var pendingStart = false

    private lateinit var fileLabel: TextView
    private lateinit var statusBadge: TextView
    private lateinit var urlLabel: TextView
    private lateinit var altIpsBox: LinearLayout
    private lateinit var statsLabel: TextView
    private lateinit var errorLabel: TextView
    private lateinit var startStopBtn: TextView
    private lateinit var batteryCard: LinearLayout
    private lateinit var copyBtn: TextView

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
            add(text("3. En PS MTP Explorer Next: Triángulo → Install from URL → escribe la URL corta → Start BGFT. Cuando salga en Descargas, cierra la app y juega.", 14, 400, subtle))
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
        }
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
            statsLabel.text = "Enviado: ${displayBytes(s.bytesServed)}  ·  Vel: ${displayBytes(s.speedBps)}/s\n" +
                "Peticiones: ${s.totalRequests}  ·  Activas: ${s.activeConnections}  ·  PS4: $client\n" +
                "Último rango: $range"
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
