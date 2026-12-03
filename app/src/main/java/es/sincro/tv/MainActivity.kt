package es.sincro.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.wireguard.android.backend.Tunnel
import es.sincro.tv.data.AutoAssign
import es.sincro.tv.data.Channel
import es.sincro.tv.data.Countries
import es.sincro.tv.data.Follow
import es.sincro.tv.data.GuideCache
import es.sincro.tv.data.LiveGuide
import es.sincro.tv.data.Match
import es.sincro.tv.data.Names
import es.sincro.tv.data.Schedule
import es.sincro.tv.data.Stations
import es.sincro.tv.net.GluetunClient
import es.sincro.tv.net.Net
import es.sincro.tv.net.ProtonCatalog
import es.sincro.tv.net.VpnController
import es.sincro.tv.player.PlayerStateBus
import es.sincro.tv.ui.QrCode
import es.sincro.tv.ui.Ui
import es.sincro.tv.ui.Ui.background
import es.sincro.tv.ui.Ui.badge
import es.sincro.tv.ui.Ui.button
import es.sincro.tv.ui.Ui.chip
import es.sincro.tv.ui.Ui.dp
import es.sincro.tv.ui.Ui.hbox
import es.sincro.tv.ui.Ui.lp
import es.sincro.tv.ui.Ui.margins
import es.sincro.tv.ui.Ui.text
import es.sincro.tv.ui.Ui.vbox
import es.sincro.tv.web.SetupServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val app get() = App.instance
    private val scope = MainScope()

    private lateinit var status: TextView
    private lateinit var help: TextView
    private lateinit var list: RecyclerView
    private lateinit var sportBar: LinearLayout
    private lateinit var filterBtn: Button
    private lateinit var netBtn: Button
    private lateinit var updateBtn: Button

    private val adapter = MatchAdapter()
    private var vpnError: String? = null
    private var loading = false
    private var guideNote: String? = null
    private var selectedSport: String? = null
    private var lastAll: List<Match> = emptyList()
    private var lastMatches: Result<List<Match>>? = null
    private var lastPlaylist: Result<Any>? = null
    private var pendingUpdate: Updater.Release? = null
    private var searching = false
    private var lastBackPressMs = 0L
    private var lastMappingCount = -1

    private fun filterLabel() = if (app.prefs.onlyTeams) "★ Lo que sigo" else "☰ Todo"

    private fun toggleFilter() {
        app.prefs.onlyTeams = !app.prefs.onlyTeams
        selectedSport = null
        filterBtn.text = filterLabel()
        showMatches(lastAll)
        list.scrollToPosition(0)
        lastMatches?.let { status.text = statusLine(it, lastPlaylist) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = vbox().apply { setPadding(dp(44), dp(22), dp(44), dp(12)) }

        // Cabecera
        val header = hbox()
        val titleRow = hbox().apply {
            addView(text(32f, light = true).apply { text = "Sincro TV" })
            addView(
                badge("v${Updater.installedName(this@MainActivity)}", Ui.ACCENT).margins(l = dp(10)),
            )
        }
        header.addView(titleRow, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        netBtn = button("Red / VPN", compact = true) { showNetworkDialog() }
        header.addView(netBtn.margins(r = dp(8)))
        filterBtn = button(filterLabel(), compact = true) { toggleFilter() }
        header.addView(filterBtn.margins(r = dp(8)))
        header.addView(button("Ver canal", compact = true) { openPicker(null, null, null) }.margins(r = dp(8)))
        header.addView(button("Actualizar", compact = true) { loadAll(force = true) }.margins(r = dp(8)))
        updateBtn = button("⬆ Actualizar", compact = true) { pendingUpdate?.let { askUpdate(it) } }.apply { visibility = View.GONE }
        header.addView(updateBtn.margins(r = dp(8)))
        header.addView(button("Ajustes · QR", compact = true) { showSettingsQrDialog() })
        root.addView(header, lp())

        status = text(14f, Ui.MUTED).apply { setPadding(0, dp(6), 0, dp(6)) }
        root.addView(status, lp())

        // Barra rápida de deportes
        sportBar = hbox()
        val sportScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(sportBar)
        }
        root.addView(sportScroll, lp().apply { setMargins(0, 0, 0, dp(8)) })

        help = text(19f).apply { visibility = View.GONE; setLineSpacing(0f, 1.25f) }
        root.addView(help, lp())

        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
            clipToPadding = false
            itemAnimator = null
            setPadding(dp(4), dp(2), dp(4), dp(24))
        }
        root.addView(list, lp(h = 0, weight = 1f))
        window.setBackgroundDrawable(background())
        setContentView(root)

        app.onConfigChanged = { loadAll(force = true) }
        startServer()
        prepareVpnThenLoad()
        checkUpdate(silent = true)
    }

    private fun startServer() {
        if (app.server != null) return
        try { app.server = SetupServer().also { it.start() } } catch (_: Exception) { app.server = null }
    }

    private fun settingsUrl() = "http://${lanAddress() ?: "IP-DEL-FIRE-TV"}:${SetupServer.PORT}"

    private fun prepareVpnThenLoad() {
        val needConsent = app.prefs.networkMode in setOf(NetworkMode.AUTO, NetworkMode.WIREGUARD) && app.vpn.isConfigured()
        if (needConsent && !(app.prefs.networkMode == NetworkMode.AUTO && app.prefs.proxy.isNotBlank())) {
            val consent = VpnService.prepare(this)
            if (consent != null) {
                startActivityForResult(consent, REQ_VPN)
                return
            }
        }
        loadAll()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            vpnError = if (resultCode == RESULT_OK) null else "no has dado permiso para la VPN"
            loadAll()
        }
    }

    private fun loadAll(force: Boolean = false) {
        if (loading) return
        val p = app.prefs
        if (p.m3u.isBlank()) {
            help.visibility = View.VISIBLE
            help.text = "Primero hay que configurar Sincro TV 2.0.\n\n" +
                "Pulsa «Ajustes · QR» arriba para escanear el código con el móvil, o abre en tu navegador:\n\n" +
                "    ${settingsUrl()}\n\n" +
                "Ahí configuras tu lista IPTV, el proxy de Gluetun (Raspberry) y/o tus perfiles de Proton VPN."
            status.text = "Esperando configuración inicial · ${settingsUrl()}"
            adapter.submit(emptyList())
            return
        }
        help.visibility = View.GONE
        loading = true

        if (adapter.itemCount == 0) {
            GuideCache.load(filesDir)?.let { cached ->
                showMatches(Schedule.upcoming(cached, Clock.madrid()))
            }
        }

        scope.launch {
            try {
                // 1. Descarga la guía PRIMERO (antes de levantar la VPN WireGuard interna),
                //    así sport-tv-guide.live recibe tu IP directa y no sufre bloqueos/paginación cortada por la VPN!
                status.text = "Actualizando la guía deportiva…"
                guideNote = null
                val matchesJob = async(Dispatchers.IO) {
                    val first: () -> List<Match> = if (p.guide == "futbolenlatv") Schedule::fetch else LiveGuide::fetch
                    val second: () -> List<Match> = if (p.guide == "futbolenlatv") LiveGuide::fetch else Schedule::fetch
                    runCatching(first).recoverCatching { e1 ->
                        second().also { guideNote = "guía de reserva (${e1.message})" }
                    }
                }

                // Si usamos Gluetun (no cambia la interfaz de red del Fire TV), podemos preparar red y lista en paralelo
                val useLocalWg = p.networkMode == NetworkMode.WIREGUARD || (p.networkMode == NetworkMode.AUTO && p.proxy.isBlank())
                val matches = if (useLocalWg) {
                    matchesJob.await()
                } else {
                    if (p.networkMode != NetworkMode.DIRECT) {
                        vpnError = withContext(Dispatchers.IO) { Net.prepare(app, forceCheck = true) }
                    } else {
                        withContext(Dispatchers.IO) { Net.prepare(app, forceCheck = true) }
                    }
                    matchesJob.await()
                }

                matches.getOrNull()?.let { ms ->
                    showMatches(ms)
                    if (ms.isNotEmpty()) {
                        withContext(Dispatchers.IO) { GuideCache.save(filesDir, ms) }
                    }
                }
                lastMatches = matches

                // 2. Si tocaba VPN WireGuard local, la levantamos AHORA (ya con la guía en pantalla!)
                if (useLocalWg && p.networkMode != NetworkMode.DIRECT) {
                    status.text = statusLine(matches, null) + "   ·   Conectando VPN…"
                    vpnError = withContext(Dispatchers.IO) { Net.prepare(app, forceCheck = true) }
                    if (vpnError?.contains("permiso") == true) {
                        val consent = VpnService.prepare(this@MainActivity)
                        if (consent != null) {
                            loading = false
                            startActivityForResult(consent, REQ_VPN)
                            return@launch
                        }
                    }
                }
                updateNetButtonLabel()
                app.startRadio()

                // 3. Cargar / actualizar lista IPTV sobre la ruta VPN/Gluetun ya lista
                lastPlaylist = null
                var lastPlaylistMsg = "Cargando lista IPTV…"
                status.text = statusLine(matches, null) + "   ·   $lastPlaylistMsg"
                val playlist = withContext(Dispatchers.IO) {
                    runCatching {
                        app.playlist.ensureLoaded(p.m3u, force) { msg ->
                            lastPlaylistMsg = msg
                            runOnUiThread {
                                val lm = lastMatches
                                if (lm != null && lastPlaylist == null) {
                                    status.text = statusLine(lm, null) + "   ·   $msg"
                                }
                            }
                        }
                    }
                }
                lastPlaylist = playlist
                status.text = statusLine(matches, playlist)
                updateNetButtonLabel()
            } finally {
                loading = false
            }
        }
    }

    private fun updateNetButtonLabel() {
        netBtn.text = when {
            Net.viaRaspberry -> if (Net.lastExitCountry.isNotBlank()) "🌐 Gluetun · ${Net.lastExitCountry.substringBefore(" ·")}" else "🌐 Gluetun"
            app.vpn.state == Tunnel.State.UP -> {
                val lbl = app.prefs.activeProtonLabel.ifBlank { app.prefs.activeVpnProfile()?.name ?: "Proton" }
                "🔒 ${lbl.take(22)}"
            }
            app.prefs.networkMode == NetworkMode.DIRECT -> "🌐 Directo"
            else -> "🌐 Red / VPN"
        }
    }

    private fun statusLine(matches: Result<List<Match>>, playlist: Result<Any>?): String {
        val p = app.prefs
        val parts = mutableListOf<String>()
        parts += Net.activeRouteLabel(app)
        if (vpnError != null && !Net.viaRaspberry && app.vpn.state != Tunnel.State.UP) parts += "Error red: $vpnError"
        playlist?.let {
            parts += it.fold(
                { "${NumberFormat.getInstance(Locale("es", "ES")).format(app.playlist.count())} canales" },
                { e -> "Lista: ${e.message}" },
            )
        }
        parts += "Buffer: ${p.bufferProfile.label}"
        val totalGuide = matches.getOrNull()?.size
        val guideCountStr = if (totalGuide != null) " ($totalGuide eventos)" else ""
        parts += (if (p.guide == "futbolenlatv") "futbolenlatv.es" else "Live Guide") + guideCountStr +
            (if (p.onlyTeams) " · Lo que sigo" else "")
        guideNote?.let { parts += it }
        if (Clock.wrong) parts += "Reloj ${Clock.describe()}: hora internet"
        matches.exceptionOrNull()?.let { parts += "Guía: " + explainError(it) }
        parts += "Móvil: ${settingsUrl()}"
        return parts.joinToString("   ·   ")
    }

    private fun explainError(e: Throwable): String {
        val msg = e.message.orEmpty()
        return if (e is Error || msg.isBlank() || !msg.contains(' '))
            "fallo interno (${e.javaClass.simpleName}${if (msg.isNotBlank()) " $msg" else ""})"
        else msg
    }

    // ---------- Selector de Red / Gluetun / Proton VPN en TV ----------

    private fun showNetworkDialog() {
        val p = app.prefs
        val profiles = p.vpnProfiles()
        val recents = p.recentProtonServers()
        val items = mutableListOf<Pair<String, () -> Unit>>()

        // Selector completo estilo app de Proton
        items += "🌍 Selector de países Proton VPN (todos los servidores)" to { openProtonCountryPicker() }

        // Recientes de Proton en 1 clic
        for (srv in recents.take(4)) {
            val active = !Net.viaRaspberry && app.vpn.state == Tunnel.State.UP && p.activeVpnProfileId == "proton:${srv.name}"
            val mark = if (active) "🔒 " else "⚡ "
            items += "${mark}Proton: ${srv.fullLabel}" to { connectProtonServer(srv) }
        }

        if (p.proxy.isNotBlank()) {
            items += "🔄 Rotar servidor VPN en Raspberry (Gluetun)" to {
                runNetworkAction("Reiniciando túnel VPN en Gluetun…") {
                    val st = GluetunClient.restartTunnel(p.proxy, p.gluetunControl, p.gluetunApiKey)
                    Net.prepare(app, forceCheck = true)
                    if (st.controlReachable && st.vpnRunning) "Gluetun reconectado: ${st.summary()}"
                    else st.error ?: "No se pudo reiniciar Gluetun."
                }
            }
            items += "🔍 Comprobar salida actual de Gluetun (${p.proxy})" to {
                runNetworkAction("Comprobando salida de Gluetun…") {
                    val st = GluetunClient.status(p.proxy, p.gluetunControl, p.gluetunApiKey)
                    val proxyMsg = Net.testProxy(p.proxy)
                    if (st.controlReachable) "Control: ${st.summary()}\nProxy: $proxyMsg" else "Proxy: $proxyMsg\n(${st.error})"
                }
            }
        }

        // Modos de red
        for (mode in NetworkMode.values()) {
            val mark = if (p.networkMode == mode) "✓ " else "   "
            items += "${mark}Modo: ${mode.label}" to {
                p.networkMode = mode
                runNetworkAction("Aplicando ${mode.label}…") {
                    val err = Net.prepare(app, forceCheck = true)
                    err?.let { "Aviso: $it" } ?: "Ruta activa: ${Net.activeRouteLabel(app)}"
                }
            }
        }

        // Perfiles .conf manuales guardados
        for (prof in profiles) {
            val active = !Net.viaRaspberry && p.activeVpnProfileId == prof.id && app.vpn.state == Tunnel.State.UP
            val mark = if (active) "🔒 " else "   "
            items += "${mark}Perfil .conf: ${prof.name}" to {
                p.selectVpnProfile(prof.id)
                p.networkMode = NetworkMode.WIREGUARD
                val consent = VpnService.prepare(this)
                if (consent != null) {
                    startActivityForResult(consent, REQ_VPN)
                } else {
                    runNetworkAction("Conectando ${prof.name}…") {
                        val err = Net.prepare(app, forceCheck = true)
                        err?.let { "Error VPN: $it" } ?: "Conectado a ${prof.name}"
                    }
                }
            }
        }

        // Perfil de buffer rápido
        items += "🎞 Buffer actual: ${p.bufferProfile.label} (cambiar)" to { showBufferDialog() }

        AlertDialog.Builder(this, Ui.DIALOG)
            .setTitle("Red, Gluetun y Proton VPN")
            .setItems(items.map { it.first }.toTypedArray()) { _, idx -> items[idx].second() }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun openProtonCountryPicker(forceRefresh: Boolean = false) {
        if (app.prefs.protonBaseConf() == null) {
            AlertDialog.Builder(this, Ui.DIALOG)
                .setTitle("Falta tu clave de Proton")
                .setMessage("Para usar el selector de todos los servidores de Proton, sube primero un fichero .conf cualquiera de Proton desde la web de Ajustes (${settingsUrl()}).\n\nSincro TV reutilizará tu PrivateKey para conectar a cualquier país.")
                .setPositiveButton("Vale", null)
                .show()
            return
        }
        val dlg = AlertDialog.Builder(this, Ui.DIALOG).setMessage("Cargando catálogo de servidores Proton…").setCancelable(false).show()
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { ProtonCatalog.load(filesDir, forceRefresh) } }
            dlg.dismiss()
            res.onFailure { e ->
                AlertDialog.Builder(this@MainActivity, Ui.DIALOG).setTitle("Catálogo Proton")
                    .setMessage("No se pudo cargar la lista: ${e.message}")
                    .setPositiveButton("Vale", null).show()
            }.onSuccess { servers ->
                val countries = ProtonCatalog.countries(servers)
                val labels = arrayOf("🔄 Actualizar catálogo de servidores (${servers.size})") +
                    countries.map { "${it.labelEs}  (${it.count} servidores)" }.toTypedArray()
                AlertDialog.Builder(this@MainActivity, Ui.DIALOG)
                    .setTitle("Proton VPN · Elige país (${countries.size})")
                    .setItems(labels) { _, i ->
                        if (i == 0) openProtonCountryPicker(forceRefresh = true)
                        else openProtonServerPicker(servers, countries[i - 1])
                    }
                    .setNegativeButton("Cerrar", null)
                    .show()
            }
        }
    }

    private fun openProtonServerPicker(all: List<ProtonCatalog.Server>, country: ProtonCatalog.CountrySummary) {
        val list = ProtonCatalog.serversIn(all, country.country)
        val labels = arrayOf("⚡ Conectar al más rápido de ${country.labelEs} (test automático)") +
            list.take(60).map { s -> "${s.displayName}" + if (s.stream) "  ★" else "" }.toTypedArray()
        AlertDialog.Builder(this, Ui.DIALOG)
            .setTitle("${country.labelEs} (${list.size} servidores)")
            .setItems(labels) { _, idx ->
                if (idx == 0) connectFastestProtonInCountry(all, country)
                else connectProtonServer(list[idx - 1])
            }
            .setNegativeButton("Atrás") { _, _ -> openProtonCountryPicker() }
            .show()
    }

    private fun connectFastestProtonInCountry(all: List<ProtonCatalog.Server>, country: ProtonCatalog.CountrySummary) {
        val consent = VpnService.prepare(this)
        if (consent != null) {
            startActivityForResult(consent, REQ_VPN)
            return
        }
        runNetworkAction("Midiendo latencia en ${country.labelEs} y conectando…") {
            val picked = ProtonCatalog.pickFastestInCountry(all, country.country)
                ?: return@runNetworkAction "No hay servidores disponibles en ${country.labelEs}."
            val (srv, ms) = picked
            app.prefs.selectProtonServer(srv)
            app.prefs.networkMode = NetworkMode.WIREGUARD
            val err = Net.prepare(app, forceCheck = true)
            if (err != null) "Error conectando a ${srv.fullLabel}: $err"
            else "Conectado a ${srv.fullLabel}" + (if (ms > 0) " ($ms ms)" else "")
        }
    }

    private fun connectProtonServer(srv: ProtonCatalog.Server) {
        val consent = VpnService.prepare(this)
        if (consent != null) {
            app.prefs.selectProtonServer(srv)
            app.prefs.networkMode = NetworkMode.WIREGUARD
            startActivityForResult(consent, REQ_VPN)
            return
        }
        runNetworkAction("Conectando a ${srv.fullLabel}…") {
            app.prefs.selectProtonServer(srv)
            app.prefs.networkMode = NetworkMode.WIREGUARD
            val err = Net.prepare(app, forceCheck = true)
            if (err != null) "Error VPN: $err" else "Conectado a ${srv.fullLabel}"
        }
    }

    private fun showBufferDialog() {
        val all = BufferProfile.values()
        val labels = all.map { (if (it == app.prefs.bufferProfile) "✓ " else "   ") + it.label }.toTypedArray()
        AlertDialog.Builder(this, Ui.DIALOG)
            .setTitle("Colchón de vídeo (anti-tirones)")
            .setItems(labels) { _, i ->
                app.prefs.bufferProfile = all[i]
                Toast.makeText(this, "Buffer: ${all[i].label}", Toast.LENGTH_SHORT).show()
                lastMatches?.let { status.text = statusLine(it, lastPlaylist) }
            }
            .show()
    }

    private fun runNetworkAction(progressText: String, action: () -> String) {
        val dlg = AlertDialog.Builder(this, Ui.DIALOG).setMessage(progressText).setCancelable(false).show()
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(action).getOrElse { "Error: ${it.message}" } }
            dlg.dismiss()
            updateNetButtonLabel()
            lastMatches?.let { status.text = statusLine(it, lastPlaylist) }
            AlertDialog.Builder(this@MainActivity, Ui.DIALOG)
                .setTitle("Red / VPN")
                .setMessage(result)
                .setPositiveButton("Vale", null)
                .show()
        }
    }

    // ---------- Ajustes + Código QR ----------

    private fun showSettingsQrDialog() {
        val url = settingsUrl()
        val box = vbox().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        val qrWrap = hbox().apply { gravity = Gravity.CENTER }
        runCatching { QrCode.toBitmap("$url/mando", 280) }.getOrNull()?.let { bmp ->
            val col = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL }
            col.addView(ImageView(this).apply { setImageBitmap(bmp) }, lp(dp(180), dp(180)))
            col.addView(text(13f, Ui.MUTED).apply { text = "Mando en directo (/mando)"; setPadding(0, dp(6), 0, 0) })
            qrWrap.addView(col.margins(r = dp(24)))
        }
        runCatching { QrCode.toBitmap(url, 280) }.getOrNull()?.let { bmp ->
            val col = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL }
            col.addView(ImageView(this).apply { setImageBitmap(bmp) }, lp(dp(180), dp(180)))
            col.addView(text(13f, Ui.MUTED).apply { text = "Ajustes y canales"; setPadding(0, dp(6), 0, 0) })
            qrWrap.addView(col)
        }
        box.addView(qrWrap)
        box.addView(
            text(15f, Ui.FG).apply {
                text = "\nDirección web (misma wifi): $url\n" +
                    "PIN para exportar claves: ${app.prefs.sessionPin}\n" +
                    "Retardo radio: ${fmtSec(app.prefs.delay)} s  ·  Audio: ${app.prefs.audioMixMode.label}\n" +
                    "Buffer: ${app.prefs.bufferProfile.label}  ·  AFR 50/60 Hz: ${if (app.prefs.autoFrameRate) "Sí" else "No"}\n" +
                    "Canales emparejados: ${app.prefs.mappingCount()}  ·  v${Updater.installedName(this@MainActivity)}"
                setLineSpacing(0f, 1.25f)
            },
        )
        AlertDialog.Builder(this, Ui.DIALOG)
            .setTitle("Ajustes y mando móvil")
            .setView(box)
            .setPositiveButton("Vale", null)
            .setNeutralButton("Buscar actualización") { _, _ -> checkUpdate(silent = false) }
            .show()
    }

    // ---------- Lista de partidos con secciones EN DIRECTO / HOY / MAÑANA ----------

    private fun rebuildSportChips(all: List<Match>) {
        val sports = all.map { it.sport }.filter { it.isNotBlank() }.distinct().sorted()
        sportBar.removeAllViews()
        if (sports.size <= 1) {
            selectedSport = null
            return
        }
        if (selectedSport != null && selectedSport !in sports) selectedSport = null
        val options = listOf<String?>(null) + sports
        for (sp in options) {
            val active = selectedSport == sp
            val c = chip(sp ?: "Todos", active) {
                selectedSport = sp
                showMatches(lastAll)
            }
            sportBar.addView(c.margins(r = dp(8)))
        }
    }

    private fun showMatches(all: List<Match>) {
        lastAll = all
        if (::filterBtn.isInitialized) filterBtn.text = filterLabel()
        val p = app.prefs
        val teams = Follow.parse(p.team)
        val leagues = Follow.parse(p.leagues)
        val sportsSel = p.sports.split(',').map { it.trim() }.filter { it.isNotBlank() }.map { Follow.sportKey(it) }.toSet()

        var ms = all.filter { sportsSel.isEmpty() || Follow.sportKey(it.sport) in sportsSel }
        if (p.onlyTeams && (teams.isNotEmpty() || leagues.isNotEmpty())) {
            ms = ms.filter { Follow.followsTeam(teams, it) || Follow.followsLeague(leagues, it) }
        }
        rebuildSportChips(ms)
        if (selectedSport != null) {
            ms = ms.filter { it.sport == selectedSport }
        }

        val now = Clock.madrid()
        val today = Schedule.formatDate(now)
        val mineSet = ms.filter { Follow.followsTeam(teams, it) }.toSet()

        fun orderByMine(l: List<Match>): List<Match> {
            val m1 = l.filter { it in mineSet }
            return m1 + l.filterNot { it in mineSet }
        }

        val liveList = orderByMine(ms.filter { it.isLive(now) })
        val todayUpcoming = orderByMine(ms.filter { it.date == today && !it.isLive(now) })
        val tomorrowList = orderByMine(ms.filter { it.date != today })

        val rows = ArrayList<Row>()
        if (liveList.isNotEmpty()) {
            rows += Row.Section("●  EN DIRECTO AHORA (${liveList.size})", live = true)
            liveList.forEach { m -> rows += Row.Item(m, m in mineSet, m.liveProgress(now), mappedCount(m)) }
        }
        if (todayUpcoming.isNotEmpty()) {
            rows += Row.Section("HOY (${todayUpcoming.size})", live = false)
            todayUpcoming.forEach { m -> rows += Row.Item(m, m in mineSet, null, mappedCount(m)) }
        }
        if (tomorrowList.isNotEmpty()) {
            rows += Row.Section("MAÑANA (${tomorrowList.size})", live = false)
            tomorrowList.forEach { m -> rows += Row.Item(m, m in mineSet, null, mappedCount(m)) }
        }

        val hadFocus = list.focusedChild != null || currentFocus === filterBtn
        adapter.submit(rows)
        if (rows.isNotEmpty() && !hadFocus) {
            val firstIdx = rows.indexOfFirst { it is Row.Item }.coerceAtLeast(0)
            list.post { list.findViewHolderForAdapterPosition(firstIdx)?.itemView?.requestFocus() }
        }
        help.visibility = if (ms.isEmpty()) View.VISIBLE else View.GONE
        if (ms.isEmpty()) {
            help.text = if (p.onlyTeams) {
                "Hoy y mañana no hay nada de lo que sigues. Pulsa «★ Lo que sigo» arriba para ver todos los partidos, o «Ver canal»."
            } else {
                "No hay partidos para hoy ni mañana. Pulsa «Ver canal» para elegir uno de tu lista."
            }
        }
    }

    private fun mappedCount(m: Match): Int = m.refs.count { app.prefs.hasMapping(it) }

    // ---------- Actualizaciones desde GitHub ----------

    private fun checkUpdate(silent: Boolean) {
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Updater.latest() } }
            val rel = r.getOrNull()
            if (rel != null && rel.versionCode > Updater.installedCode(this@MainActivity)) {
                pendingUpdate = rel
                updateBtn.text = "⬆ v${rel.versionName}"
                updateBtn.visibility = View.VISIBLE
                if (!silent || app.prefs.lastOfferedUpdate != rel.versionCode) {
                    app.prefs.lastOfferedUpdate = rel.versionCode
                    askUpdate(rel)
                }
            } else if (!silent) {
                AlertDialog.Builder(this@MainActivity, Ui.DIALOG).setTitle("Actualizaciones")
                    .setMessage(r.exceptionOrNull()?.let { "No he podido comprobarlo: ${it.message}" } ?: "Ya tienes la última versión (${Updater.installedName(this@MainActivity)}).")
                    .setPositiveButton("Vale", null).show()
            }
        }
    }

    private fun askUpdate(rel: Updater.Release) {
        AlertDialog.Builder(this, Ui.DIALOG)
            .setTitle("Nueva versión ${rel.versionName}")
            .setMessage((rel.notes.ifBlank { "Hay una versión nueva de Sincro TV." }) + "\n\n¿La instalo ahora? Tus ajustes y canales se conservan.")
            .setPositiveButton("Actualizar") { _, _ -> startUpdate(rel) }
            .setNegativeButton("Más tarde", null)
            .show()
    }

    private fun startUpdate(rel: Updater.Release) {
        if (!Updater.canInstall(this)) {
            AlertDialog.Builder(this, Ui.DIALOG)
                .setTitle("Falta un permiso")
                .setMessage("Sincro TV necesita permiso para instalar apps desconocidas.\n\nActívalo en Ajustes → Mi Fire TV → Opciones para desarrolladores → Instalar apps desconocidas → Sincro TV.")
                .setPositiveButton("Abrir ajustes") { _, _ ->
                    if (!Updater.openInstallPermission(this)) {
                        AlertDialog.Builder(this, Ui.DIALOG).setMessage("Actívalo manualmente en Ajustes → Mi Fire TV → Opciones para desarrolladores.")
                            .setPositiveButton("Vale", null).show()
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        val dlg = AlertDialog.Builder(this, Ui.DIALOG).setTitle("Descargando ${rel.versionName}…").setMessage("0 %").setCancelable(false).show()
        scope.launch {
            val f = withContext(Dispatchers.IO) {
                runCatching { Updater.download(this@MainActivity, rel) { pc -> runOnUiThread { dlg.setMessage("$pc %") } } }
            }
            dlg.dismiss()
            f.onSuccess { Updater.install(this@MainActivity, it) }
                .onFailure {
                    AlertDialog.Builder(this@MainActivity, Ui.DIALOG).setTitle("No se ha podido actualizar").setMessage(it.message)
                        .setPositiveButton("Vale", null).show()
                }
        }
    }

    // ---------- Selección de candidatos y apertura del reproductor ----------

    private class Cand(val site: String, val siteName: String, val ch: Channel, val score: Double, val spanish: Boolean)

    private fun isSpanishCandidate(siteRef: String, siteName: String, ch: Channel?, countries: Map<String, String?>): Boolean {
        val stCountry = countries[siteRef] ?: Countries.ofStationName(siteName)
        if (stCountry == "16") return true
        if (ch != null && Countries.channelIs(ch.name, ch.group, "16") == true) return true
        return false
    }

    private fun candidatesFor(m: Match): List<Cand> {
        val countries = Stations.countryIndex(filesDir)
        val out = ArrayList<Cand>()
        val unmapped = ArrayList<Triple<Int, String, Boolean>>()

        // 1. Ruta ultrarrápida: recoge primero los canales ya asignados SIN cargar el índice de 54.000 canales
        for ((i, name) in m.channels.withIndex()) {
            val ref = m.refs[i]
            val mapped = app.prefs.mappings(ref)
            val stEs = (countries[ref] ?: Countries.ofStationName(name)) == "16"
            if (mapped.isNotEmpty()) {
                mapped.forEach { ch ->
                    val es = stEs || Countries.channelIs(ch.name, ch.group, "16") == true
                    out += Cand(ref, name, ch, 10.0, es)
                }
            } else {
                unmapped += Triple(i, name, stEs)
            }
        }
        if (out.isNotEmpty()) {
            // Siempre primero las emisiones españolas (manteniendo su mejor calidad), luego el resto
            return out.distinctBy { it.ch.url }
                .sortedWith(
                    compareByDescending<Cand> { it.spanish }
                        .thenByDescending { Names.quality(it.ch.name, it.ch.group) },
                )
                .take(30)
        }

        // 2. Sin asignaciones previas: busca primero en los canales españoles de la guía y luego el resto
        if (unmapped.isEmpty()) return emptyList()
        val idx = app.playlist.index()
        val orderedUnmapped = unmapped.sortedByDescending { it.third }.take(12)
        for ((i, name, _) in orderedUnmapped) {
            val ref = m.refs[i]
            val country = countries[ref] ?: Countries.ofStationName(name)
            val clear = AutoAssign.clearMatches(idx, name, country)
            if (clear.isNotEmpty()) {
                clear.take(6).forEach { ch ->
                    out += Cand(ref, name, ch, 9.0, isSpanishCandidate(ref, name, ch, countries))
                }
                continue
            }
            idx.rank(name, 1, countryId = country).firstOrNull()?.let { (ch, sc) ->
                out += Cand(ref, name, ch, sc, isSpanishCandidate(ref, name, ch, countries))
            }
        }
        return out.distinctBy { it.ch.url }
            .sortedWith(
                compareByDescending<Cand> { it.spanish }
                    .thenByDescending { it.score }
                    .thenByDescending { Names.quality(it.ch.name, it.ch.group) },
            )
            .take(30)
    }

    private fun onMatch(m: Match, forceChoose: Boolean) {
        if (forceChoose) { chooseManually(m, true); return }
        if (searching) return
        searching = true
        val toast = Toast.makeText(this, "Buscando canales del partido…", Toast.LENGTH_SHORT).also { it.show() }
        scope.launch {
            try {
                if (app.playlist.isEmpty() && !m.refs.any { app.prefs.hasMapping(it) }) {
                    withContext(Dispatchers.IO) { runCatching { app.playlist.ensureLoaded(app.prefs.m3u) } }
                }
                val cands = withContext(Dispatchers.Default) { candidatesFor(m) }
                toast.cancel()
                val good = cands.filter { it.score >= 0.6 }.take(30)
                if (good.isNotEmpty() && good[0].score >= 0.8) {
                    startActivity(
                        PlayerActivity.intent(
                            this@MainActivity,
                            good.map { it.ch },
                            good.map { it.site },
                            good.map { it.siteName },
                            m.title,
                            auto = good[0].score < 10.0,
                        ),
                    )
                } else {
                    chooseManually(m, false, cands.firstOrNull()?.let { it.site to it.siteName })
                }
            } catch (e: Throwable) {
                toast.cancel()
                Toast.makeText(this@MainActivity, "Error al abrir el evento: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            } finally {
                searching = false
            }
        }
    }

    private fun chooseManually(m: Match, forceChoose: Boolean, best: Pair<String, String>? = null) {
        val refs = m.refs
        when {
            best != null && !forceChoose -> openPicker(best.first, best.second, m.title)
            m.channels.isEmpty() -> openPicker(null, null, m.title)
            m.channels.size == 1 && !forceChoose -> openPicker(refs[0], m.channels[0], m.title)
            else -> {
                val labels = m.channels.mapIndexed { i, s -> if (app.prefs.mapping(refs[i]) != null) "✓  $s" else s }.toTypedArray()
                AlertDialog.Builder(this, Ui.DIALOG)
                    .setTitle(if (forceChoose) "¿Qué canal quieres emparejar?" else "¿Qué canal?")
                    .setItems(labels) { _, i ->
                        val mp = app.prefs.mapping(refs[i])
                        if (mp != null && !forceChoose) play(mp, m.title) else openPicker(refs[i], m.channels[i], m.title)
                    }
                    .show()
            }
        }
    }

    private fun openPicker(site: String?, siteName: String?, title: String?) {
        startActivity(
            Intent(this, ChannelPickerActivity::class.java)
                .putExtra("site", site)
                .putExtra("siteName", siteName)
                .putExtra("title", title),
        )
    }

    private fun play(ch: Channel, title: String) {
        startActivity(PlayerActivity.intent(this, ch, title))
    }

    override fun onResume() {
        super.onResume()
        updateNetButtonLabel()
        // Evita reconstruir toda la lista al volver de un partido si no cambiaron las asignaciones (vuelta instantánea)
        val mc = app.prefs.mappingCount()
        if (lastAll.isNotEmpty() && lastMappingCount != mc) {
            lastMappingCount = mc
            showMatches(lastAll)
        } else if (lastMappingCount < 0) {
            lastMappingCount = mc
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val now = SystemClock.elapsedRealtime()
            // Absorbe pulsaciones de Atrás de rebote justo al salir de un partido
            if (now - PlayerStateBus.lastExitRealtimeMs < 1500L) {
                return true
            }
            // Doble Atrás para evitar salir accidentalmente de la app
            if (now - lastBackPressMs > 2200L) {
                lastBackPressMs = now
                Toast.makeText(this, "Pulsa Atrás otra vez para salir de Sincro TV", Toast.LENGTH_SHORT).show()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        if (isFinishing) {
            app.onConfigChanged = null
            app.radio.stop()
            app.server?.stop(); app.server = null
            val t = thread(name = "vpn-shutdown") { app.vpn.down() }
            try { t.join(1500) } catch (_: Exception) { }
        }
    }

    // ---------- Adapter con DiffUtil ----------

    private sealed class Row {
        data class Section(val label: String, val live: Boolean) : Row()
        data class Item(val m: Match, val mine: Boolean, val live: Pair<Float, Int>?, val mapped: Int) : Row()
    }

    private inner class MatchAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items = listOf<Row>()

        fun submit(newList: List<Row>) {
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = items.size
                override fun getNewListSize() = newList.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean {
                    val a = items[o]; val b = newList[n]
                    return when {
                        a is Row.Section && b is Row.Section -> a.label.substringBefore('(') == b.label.substringBefore('(')
                        a is Row.Item && b is Row.Item -> a.m.date == b.m.date && a.m.time == b.m.time && a.m.title == b.m.title
                        else -> false
                    }
                }
                override fun areContentsTheSame(o: Int, n: Int) = items[o] == newList[n]
            })
            items = newList
            diff.dispatchUpdatesTo(this)
        }

        override fun getItemViewType(position: Int) = if (items[position] is Row.Section) 0 else 1

        inner class SecVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        inner class MatchVH(
            val row: LinearLayout,
            val time: TextView,
            val liveBadge: TextView,
            val progress: ProgressBar,
            val title: TextView,
            val mappedBadge: TextView,
            val sub: TextView,
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            if (viewType == 0) {
                val tv = ctx.text(13f, Ui.MUTED, bold = true).apply {
                    setPadding(ctx.dp(8), ctx.dp(12), ctx.dp(8), ctx.dp(4))
                    isFocusable = false
                }
                return SecVH(tv)
            }
            val row = ctx.hbox().apply {
                setBackgroundResource(R.drawable.item_bg)
                isFocusable = true
                isClickable = true
                setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(12))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(0, ctx.dp(4), 0, ctx.dp(4)) }
            }
            val leftCol = ctx.vbox().apply { gravity = Gravity.CENTER_VERTICAL }
            val time = ctx.text(20f, Ui.ACCENT, bold = true, mono = true)
            val liveBadge = ctx.badge("● EN VIVO", Ui.LIVE).apply { visibility = View.GONE }
            val progress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                visibility = View.GONE
                progressDrawable = GradientDrawable().apply {
                    setColor(Ui.LIVE)
                    cornerRadius = ctx.dp(4).toFloat()
                }
            }
            leftCol.addView(time)
            leftCol.addView(liveBadge.margins(t = ctx.dp(4)))
            leftCol.addView(progress, lp(ctx.dp(110), ctx.dp(4)).apply { setMargins(0, ctx.dp(5), 0, 0) })
            row.addView(leftCol, lp(ctx.dp(150)))

            val col = ctx.vbox()
            val topLine = ctx.hbox()
            val title = ctx.text(21f, bold = true)
            val mappedBadge = ctx.badge("", Ui.OK).apply { visibility = View.GONE }
            topLine.addView(title, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            topLine.addView(mappedBadge.margins(l = ctx.dp(8)))
            val sub = ctx.text(14.5f, Ui.MUTED).apply { maxLines = 2; setPadding(0, ctx.dp(3), 0, 0) }
            col.addView(topLine)
            col.addView(sub)
            row.addView(col, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return MatchVH(row, time, liveBadge, progress, title, mappedBadge, sub)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val r = items[position]) {
                is Row.Section -> {
                    val h = holder as SecVH
                    h.tv.text = r.label
                    h.tv.setTextColor(if (r.live) Ui.LIVE else Ui.MUTED)
                }
                is Row.Item -> {
                    val h = holder as MatchVH
                    val m = r.m
                    h.time.text = m.time
                    if (r.live != null) {
                        h.liveBadge.visibility = View.VISIBLE
                        h.liveBadge.text = "● EN VIVO · ${r.live.second}'"
                        h.progress.visibility = View.VISIBLE
                        h.progress.progress = (r.live.first * 100).toInt().coerceIn(4, 100)
                    } else {
                        h.liveBadge.visibility = View.GONE
                        h.progress.visibility = View.GONE
                    }
                    h.title.text = if (r.mine) Ui.starred(m.title) else m.title
                    if (r.mapped > 0) {
                        h.mappedBadge.visibility = View.VISIBLE
                        h.mappedBadge.text = "✓ ${r.mapped}"
                    } else {
                        h.mappedBadge.visibility = View.GONE
                    }
                    val refs = m.refs
                    val countries = Stations.countryIndex(filesDir)
                    // En la tarjeta del partido muestra primero los canales españoles
                    val orderedChans = m.channels.indices.sortedByDescending { i ->
                        (countries[refs[i]] ?: Countries.ofStationName(m.channels[i])) == "16"
                    }
                    val chans = orderedChans.joinToString(", ") { i ->
                        val s = m.channels[i]
                        if (app.prefs.hasMapping(refs[i])) "✓ $s" else s
                    }
                    val shown = if (m.channels.size > 6) chans.split(", ").take(6).joinToString(", ") + " y ${m.channels.size - 6} más" else chans
                    val comp = if (m.isFootball) m.competition else "${m.sport} · ${m.competition}"
                    h.sub.text = listOf(comp, shown.ifBlank { "Sin canal en la guía" }).filter { it.isNotBlank() }.joinToString("   ·   ")
                    h.row.setOnClickListener { onMatch(m, false) }
                    h.row.setOnLongClickListener { onMatch(m, true); true }
                }
            }
        }
    }

    companion object {
        private const val REQ_VPN = 1
    }
}
