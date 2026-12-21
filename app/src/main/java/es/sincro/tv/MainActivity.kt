package es.sincro.tv

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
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
import es.sincro.tv.data.TeamLogos
import es.sincro.tv.net.GluetunClient
import es.sincro.tv.net.Net
import es.sincro.tv.net.ProtonCatalog
import es.sincro.tv.net.SyncClient
import es.sincro.tv.net.VpnController
import es.sincro.tv.player.PlayerStateBus
import es.sincro.tv.ui.CrestLoader
import es.sincro.tv.ui.QrCode
import es.sincro.tv.ui.TvDialogs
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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.NumberFormat
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val app get() = App.instance
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, _ -> })
    private val ui = Handler(Looper.getMainLooper())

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
    @Volatile private var cachedLanIp: String? = null
    private var renderJob: Job? = null

    /** Actualiza cada 60 s los badges EN VIVO y minutos transcurridos mientras la guía está visible. */
    private val liveTick = object : Runnable {
        override fun run() {
            if (lastAll.isNotEmpty() && !loading) showMatches(lastAll)
            ui.postDelayed(this, 60_000L)
        }
    }

    /** Detiene la radio de fondo tras 90 s si la app se queda en segundo plano sin reproductor activo (ej. botón Home). */
    private val bgRadioStop = Runnable {
        if (PlayerStateBus.controller == null) {
            app.radio.stop()
        }
    }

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
        scope.launch {
            cachedLanIp = withContext(Dispatchers.IO) { lanAddress() }
            lastMatches?.let { status.text = statusLine(it, lastPlaylist) }
        }
        prepareVpnThenLoad()
        checkUpdate(silent = true)
    }

    private fun startServer() {
        if (app.server != null) return
        try { app.server = SetupServer().also { it.start() } } catch (_: Exception) { app.server = null }
    }

    private fun settingsUrl() = "http://${cachedLanIp ?: "IP-DEL-FIRE-TV"}:${SetupServer.PORT}"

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
        if (p.m3u.isBlank() && p.syncUrl.isBlank()) {
            help.visibility = View.VISIBLE
            help.text = "Primero hay que configurar Sincro TV 3.2.\n\n" +
                "Pulsa «Ajustes · QR» arriba para escanear el código con el móvil, o abre en tu navegador:\n\n" +
                "    ${settingsUrl()}\n\n" +
                "Ahí puedes introducir tu lista IPTV o conectar la sincronización centralizada con tu Raspberry Pi."
            status.text = "Esperando configuración inicial · ${settingsUrl()}"
            adapter.submit(emptyList())
            return
        }
        help.visibility = View.GONE
        loading = true

        scope.launch {
            try {
                if (cachedLanIp == null) {
                    cachedLanIp = withContext(Dispatchers.IO) { lanAddress() }
                }
                val initialLogos = withContext(Dispatchers.IO) { TeamLogos.loadCached(filesDir) }
                if (adapter.itemCount == 0 && p.m3u.isNotBlank()) {
                    val cached = withContext(Dispatchers.IO) { GuideCache.load(filesDir) }
                    cached?.let { showMatches(TeamLogos.enrich(Schedule.upcoming(it, Clock.local()), initialLogos, replaceExisting = true)) }
                }
                // 0. Sincronización centralizada con Raspberry Pi (si está configurada):
                //    descarga cambios más recientes antes de cargar la guía y la lista IPTV.
                if (p.syncUrl.isNotBlank()) {
                    status.text = "Sincronizando configuración con Raspberry…"
                    val syncRes = withContext(Dispatchers.IO) { SyncClient.sync(app, SyncClient.Mode.AUTO) }
                    if (syncRes.action == SyncClient.Action.PULLED) {
                        lastMappingCount = p.mappingCount()
                        if (::filterBtn.isInitialized) filterBtn.text = filterLabel()
                        updateNetButtonLabel()
                    }
                }
                if (p.m3u.isBlank()) {
                    help.visibility = View.VISIBLE
                    help.text = "Sincro TV todavía no tiene una lista IPTV.\n\n" +
                        "Abre ${settingsUrl()} para configurarla o sincronizarla desde tu Raspberry Pi."
                    status.text = p.syncLastMsg.ifBlank { "Esperando configuración inicial · ${settingsUrl()}" }
                    adapter.submit(emptyList())
                    return@launch
                }

                // 1. Prepara primero la ruta VPN / Gluetun (mientras ya se ve la guía en caché en pantalla):
                //    así sport-tv-guide.live (Cloudflare) nunca queda bloqueado por los cortes de LaLiga en operadoras españolas
                //    y el catálogo de escudos tampoco sufre cortes de socket al levantarse WireGuard.
                val useLocalWg = p.networkMode == NetworkMode.WIREGUARD || (p.networkMode == NetworkMode.AUTO && p.proxy.isBlank())
                if (p.networkMode != NetworkMode.DIRECT) {
                    status.text = if (useLocalWg) "Conectando VPN…" else "Comprobando Gluetun…"
                }
                vpnError = withContext(Dispatchers.IO) { Net.prepare(app, forceCheck = true) }
                if (vpnError?.contains("permiso") == true) {
                    val consent = VpnService.prepare(this@MainActivity)
                    if (consent != null) {
                        loading = false
                        startActivityForResult(consent, REQ_VPN)
                        return@launch
                    }
                }
                updateNetButtonLabel()
                app.startRadio()

                // 2. Descarga la guía deportiva y el catálogo de escudos ya sobre la VPN/Gluetun activa
                status.text = "Actualizando la guía deportiva…"
                guideNote = null
                val hasMissingCrests = lastAll.any { it.away.isNotBlank() && (it.homeLogo.isBlank() || it.awayLogo.isBlank()) }
                val forceLogos = force && (!initialLogos.complete || hasMissingCrests)
                val logosJob = async(Dispatchers.IO) {
                    runCatching { TeamLogos.refreshIfStale(filesDir, force = forceLogos) }.getOrDefault(initialLogos)
                }
                val matchesJob = async(Dispatchers.IO) {
                    val first: () -> List<Match> = if (p.guide == "futbolenlatv") Schedule::fetch else LiveGuide::fetch
                    val second: () -> List<Match> = if (p.guide == "futbolenlatv") LiveGuide::fetch else Schedule::fetch
                    runCatching(first).recoverCatching { e1 ->
                        second().also { guideNote = "guía de reserva (${e1.message})" }
                    }
                }

                val matches = matchesJob.await()
                val readyLogos = if (logosJob.isCompleted) runCatching { logosJob.await() }.getOrDefault(initialLogos) else initialLogos
                matches.getOrNull()?.let { ms ->
                    val enriched = TeamLogos.enrich(ms, readyLogos)
                    showMatches(enriched)
                    if (enriched.isNotEmpty()) {
                        withContext(Dispatchers.IO) { GuideCache.save(filesDir, enriched) }
                    }
                }
                lastMatches = matches

                // Si el catálogo de escudos seguía descargándose en paralelo (primera vez o caché caducada),
                // al terminar enriquece suavemente la lista sin bloquear el arranque.
                if (!logosJob.isCompleted) {
                    scope.launch {
                        val freshLogos = runCatching { logosJob.await() }.getOrDefault(TeamLogos.Catalog())
                        if (freshLogos.isNotEmpty && lastAll.isNotEmpty() && !isFinishing && !isDestroyed) {
                            val updated = TeamLogos.enrich(lastAll, freshLogos, replaceExisting = true)
                            if (updated != lastAll) {
                                showMatches(updated)
                                withContext(Dispatchers.IO) { GuideCache.save(filesDir, updated) }
                            }
                        }
                    }
                }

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
        if (p.syncUrl.isNotBlank() && p.syncRevision > 0L) parts += "☁️ Sync rev ${p.syncRevision}"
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
        val opts = mutableListOf<TvDialogs.Option>()

        if (p.proxy.isNotBlank()) {
            opts += TvDialogs.Option(
                title = "🌍 Cambiar país en Gluetun (Raspberry Pi)",
                subtitle = "WireGuard en kernel · más rápido y estable en casa",
                badge = if (Net.viaRaspberry) "Activo" else "Recomendado",
                badgeColor = Ui.OK,
                selected = Net.viaRaspberry,
            ) { openGluetunCountryPicker() }

            opts += TvDialogs.Option(
                title = "🔄 Rotar servidor en Gluetun (Raspberry Pi)",
                subtitle = "Obtiene una IP fresca en el país actual",
            ) {
                runNetworkAction("Reiniciando túnel VPN en Gluetun…") {
                    val st = GluetunClient.restartTunnel(p.proxy, p.gluetunControl, p.gluetunApiKey)
                    Net.updateExitInfo(st)
                    Net.prepare(app, forceCheck = true)
                    if (st.controlReachable && st.vpnRunning) "Gluetun reconectado: ${st.summary()}"
                    else st.error ?: "No se pudo reiniciar Gluetun."
                }
            }

            opts += TvDialogs.Option(
                title = "🔍 Comprobar salida actual de Gluetun",
                subtitle = "Proxy ${p.proxy}" + (p.gluetunControl.takeIf { it.isNotBlank() }?.let { " · Control $it" } ?: ""),
            ) {
                runNetworkAction("Comprobando salida de Gluetun…") {
                    val st = GluetunClient.status(p.proxy, p.gluetunControl, p.gluetunApiKey)
                    Net.updateExitInfo(st)
                    val proxyMsg = Net.testProxy(p.proxy)
                    if (st.controlReachable) "Control: ${st.summary()}\nProxy: $proxyMsg" else "Proxy: $proxyMsg\n(${st.error})"
                }
            }
        }

        if (p.syncUrl.isNotBlank()) {
            opts += TvDialogs.Option(
                title = "☁️ Sincronizar configuración con Raspberry",
                subtitle = p.syncLastMsg.ifBlank { p.syncUrl },
                badge = if (p.syncRevision > 0L) "rev ${p.syncRevision}" else null,
                badgeColor = Ui.ACCENT,
            ) {
                runNetworkAction("Sincronizando con Raspberry Pi…") {
                    val r = SyncClient.sync(app, SyncClient.Mode.AUTO)
                    if (r.action == SyncClient.Action.PULLED) {
                        runOnUiThread { loadAll(force = false) }
                    }
                    r.message
                }
            }
        }

        // Selector local WireGuard en Fire TV (viajes)
        opts += TvDialogs.Option(
            title = "🔒 Selector Proton WireGuard en Fire TV",
            subtitle = "Túnel local con MTU 1280 automático (ideal para viajes)",
        ) { openProtonCountryPicker() }

        for (srv in recents.take(4)) {
            val active = !Net.viaRaspberry && app.vpn.state == Tunnel.State.UP && p.activeVpnProfileId == "proton:${srv.name}"
            opts += TvDialogs.Option(
                title = (if (active) "🔒 " else "⚡ ") + "Proton Fire TV: ${srv.fullLabel}",
                badge = if (active) "Activo" else null,
                selected = active,
            ) { connectProtonServer(srv) }
        }

        // Modos de red
        for (mode in NetworkMode.values()) {
            val sel = p.networkMode == mode
            opts += TvDialogs.Option(
                title = (if (sel) "✓ " else "") + "Modo: ${mode.label}",
                badge = if (sel) "Actual" else null,
                selected = sel,
            ) {
                p.networkMode = mode
                app.scheduleSyncPush()
                runNetworkAction("Aplicando ${mode.label}…") {
                    val err = Net.prepare(app, forceCheck = true)
                    err?.let { "Aviso: $it" } ?: "Ruta activa: ${Net.activeRouteLabel(app)}"
                }
            }
        }

        // Perfiles .conf manuales guardados
        for (prof in profiles) {
            val active = !Net.viaRaspberry && p.activeVpnProfileId == prof.id && app.vpn.state == Tunnel.State.UP
            opts += TvDialogs.Option(
                title = (if (active) "🔒 " else "") + "Perfil .conf: ${prof.name}",
                badge = if (active) "Activo" else null,
                selected = active,
            ) {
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

        opts += TvDialogs.Option(
            title = "🎞 Buffer de vídeo: ${p.bufferProfile.label}",
            subtitle = "Cambiar colchón anti-tirones de ExoPlayer",
        ) { showBufferDialog() }

        TvDialogs.showList(
            this,
            "Red, Gluetun y Proton VPN",
            subtitle = Net.activeRouteLabel(app),
            options = opts,
            widthDp = 620,
        )
    }

    private fun openGluetunCountryPicker() {
        val p = app.prefs
        val opts = ProtonCatalog.GLUETUN_COUNTRIES.map { (en, es) ->
            val current = Net.lastExitCountry.contains(en, true)
            TvDialogs.Option(
                title = (if (current) "✓ " else "") + es,
                subtitle = en,
                badge = if (current) "Actual" else null,
                selected = current,
            ) {
                runNetworkAction("Cambiando país en Gluetun a $es…") {
                    val st = GluetunClient.switchCountry(p.proxy, p.gluetunControl, p.gluetunApiKey, en)
                    if (st.controlReachable && st.vpnRunning) {
                        Net.updateExitInfo(st)
                        if (p.networkMode == NetworkMode.WIREGUARD) p.networkMode = NetworkMode.GLUETUN
                        Net.prepare(app, forceCheck = true)
                        "Gluetun conectado en $es:\n${st.summary()}"
                    } else {
                        st.error ?: "No se pudo cambiar de país en Gluetun."
                    }
                }
            }
        }
        TvDialogs.showList(
            this,
            "Gluetun · Elige país (Raspberry Pi)",
            subtitle = "Cambia el servidor de Proton en la Raspberry sin perder velocidad",
            options = opts,
            negativeLabel = "Atrás",
            onNegative = { showNetworkDialog() },
        )
    }

    private fun openProtonCountryPicker(forceRefresh: Boolean = false) {
        if (app.prefs.protonBaseConf() == null) {
            TvDialogs.showMessage(
                this,
                "Falta tu clave de Proton",
                "Para usar el selector local de servidores de Proton en el Fire TV, sube primero un fichero .conf desde Ajustes (${settingsUrl()}).\n\nSincro TV reutilizará tu PrivateKey con MTU = 1280 automático.",
            )
            return
        }
        val (dlg, _) = TvDialogs.showProgress(this, "Cargando catálogo de servidores Proton…")
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { ProtonCatalog.load(filesDir, forceRefresh) } }
            TvDialogs.safeDismiss(dlg)
            res.onFailure { e ->
                TvDialogs.showMessage(this@MainActivity, "Catálogo Proton", "No se pudo cargar la lista: ${e.message}")
            }.onSuccess { servers ->
                val countries = ProtonCatalog.countries(servers)
                val opts = mutableListOf(
                    TvDialogs.Option("🔄 Actualizar catálogo de servidores (${servers.size})") {
                        openProtonCountryPicker(forceRefresh = true)
                    },
                )
                countries.forEach { c ->
                    opts += TvDialogs.Option(c.labelEs, subtitle = "${c.count} servidores") {
                        openProtonServerPicker(servers, c)
                    }
                }
                TvDialogs.showList(
                    this@MainActivity,
                    "Proton WireGuard (Fire TV) · Elige país (${countries.size})",
                    options = opts,
                )
            }
        }
    }

    private fun openProtonServerPicker(all: List<ProtonCatalog.Server>, country: ProtonCatalog.CountrySummary) {
        val list = ProtonCatalog.serversIn(all, country.country)
        val opts = mutableListOf(
            TvDialogs.Option(
                title = "⚡ Conectar al más rápido de ${country.labelEs}",
                subtitle = "Test de latencia automático",
                badge = "Auto",
                badgeColor = Ui.ACCENT,
            ) { connectFastestProtonInCountry(all, country) },
        )
        list.take(60).forEach { s ->
            opts += TvDialogs.Option(
                title = s.displayName,
                badge = if (s.stream) "Streaming" else null,
            ) { connectProtonServer(s) }
        }
        TvDialogs.showList(
            this,
            "${country.labelEs} (${list.size} servidores)",
            options = opts,
            negativeLabel = "Atrás",
            onNegative = { openProtonCountryPicker() },
        )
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
        val opts = BufferProfile.values().map { bp ->
            val sel = bp == app.prefs.bufferProfile
            TvDialogs.Option(
                title = (if (sel) "✓ " else "") + bp.label,
                badge = if (sel) "Actual" else null,
                selected = sel,
            ) {
                app.prefs.bufferProfile = bp
                Toast.makeText(this, "Buffer: ${bp.label}", Toast.LENGTH_SHORT).show()
                lastMatches?.let { status.text = statusLine(it, lastPlaylist) }
            }
        }
        TvDialogs.showList(this, "Colchón de vídeo (anti-tirones)", options = opts)
    }

    private fun runNetworkAction(progressText: String, action: () -> String) {
        val (dlg, _) = TvDialogs.showProgress(this, progressText)
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(action).getOrElse { "Error: ${it.message}" } }
            TvDialogs.safeDismiss(dlg)
            updateNetButtonLabel()
            lastMatches?.let { status.text = statusLine(it, lastPlaylist) }
            TvDialogs.showMessage(this@MainActivity, "Red / VPN", result)
            if ((guideNote != null || lastAll.isEmpty()) && !loading && !isFinishing && !isDestroyed) {
                loadAll(force = false)
            }
        }
    }

    // ---------- Ajustes + Código QR ----------

    private fun showSettingsQrDialog() {
        val url = settingsUrl()
        val box = vbox().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(4))
        }
        val qrWrap = hbox().apply { gravity = Gravity.CENTER }
        runCatching { QrCode.toBitmap("$url/mando", 280) }.getOrNull()?.let { bmp ->
            val col = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL }
            col.addView(ImageView(this).apply { setImageBitmap(bmp) }, lp(dp(170), dp(170)))
            col.addView(text(13f, Ui.MUTED).apply { text = "Mando en directo (/mando)"; setPadding(0, dp(6), 0, 0) })
            qrWrap.addView(col.margins(r = dp(24)))
        }
        runCatching { QrCode.toBitmap(url, 280) }.getOrNull()?.let { bmp ->
            val col = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL }
            col.addView(ImageView(this).apply { setImageBitmap(bmp) }, lp(dp(170), dp(170)))
            col.addView(text(13f, Ui.MUTED).apply { text = "Ajustes y canales"; setPadding(0, dp(6), 0, 0) })
            qrWrap.addView(col)
        }
        box.addView(qrWrap)
        val infoMsg = "Dirección web (misma wifi): $url\n" +
            "PIN para exportar claves: ${app.prefs.sessionPin}\n" +
            "Zona horaria: ${Clock.localZone().id}  ·  Retardo radio: ${fmtSec(app.prefs.delay)} s\n" +
            "Buffer: ${app.prefs.bufferProfile.label}  ·  AFR 50/60 Hz: ${if (app.prefs.autoFrameRate) "Sí" else "No"}\n" +
            "Canales emparejados: ${app.prefs.mappingCount()}  ·  v${Updater.installedName(this@MainActivity)}"

        TvDialogs.showMessage(
            this,
            "Ajustes y mando móvil",
            infoMsg,
            positiveLabel = "Vale",
            neutralLabel = "Buscar actualización",
            onNeutral = { checkUpdate(silent = false) },
            customContent = box,
            widthDp = 600,
        )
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

    private fun buildSubText(m: Match, countries: Map<String, String?>): String {
        val refs = m.refs
        val orderedChans = m.channels.indices.sortedByDescending { i ->
            (countries[refs[i]] ?: Countries.ofStationName(m.channels[i])) == "16"
        }
        val formatted = orderedChans.map { i ->
            val s = m.channels[i]
            if (app.prefs.hasMapping(refs[i])) "✓ $s" else s
        }
        val shown = if (formatted.size > 6) {
            formatted.take(6).joinToString(", ") + " y ${formatted.size - 6} más"
        } else {
            formatted.joinToString(", ")
        }
        val comp = if (m.isFootball) m.competition else "${m.sport} · ${m.competition}"
        return listOf(comp, shown.ifBlank { "Sin canal en la guía" }).filter { it.isNotBlank() }.joinToString("   ·   ")
    }

    private fun showMatches(all: List<Match>) {
        lastAll = all
        if (::filterBtn.isInitialized) filterBtn.text = filterLabel()
        renderJob?.cancel()
        renderJob = scope.launch {
            val p = app.prefs
            val selected = selectedSport
            val computed = withContext(Dispatchers.Default) {
                val teams = Follow.parse(p.team)
                val leagues = Follow.parse(p.leagues)
                val sportsSel = p.sports.split(',').map { it.trim() }.filter { it.isNotBlank() }.map { Follow.sportKey(it) }.toSet()

                var baseMs = all.filter { sportsSel.isEmpty() || Follow.sportKey(it.sport) in sportsSel }
                if (p.onlyTeams && (teams.isNotEmpty() || leagues.isNotEmpty())) {
                    baseMs = baseMs.filter { Follow.followsTeam(teams, it) || Follow.followsLeague(leagues, it) }
                }
                val ms = if (selected != null) baseMs.filter { it.sport == selected } else baseMs

                val now = Clock.local()
                val today = Schedule.formatDate(now)
                val countries = Stations.countryIndex(filesDir)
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
                    liveList.forEach { m -> rows += Row.Item(m, m in mineSet, m.liveProgress(now), mappedCount(m), buildSubText(m, countries)) }
                }
                if (todayUpcoming.isNotEmpty()) {
                    rows += Row.Section("HOY (${todayUpcoming.size})", live = false)
                    todayUpcoming.forEach { m -> rows += Row.Item(m, m in mineSet, null, mappedCount(m), buildSubText(m, countries)) }
                }
                if (tomorrowList.isNotEmpty()) {
                    rows += Row.Section("MAÑANA (${tomorrowList.size})", live = false)
                    tomorrowList.forEach { m -> rows += Row.Item(m, m in mineSet, null, mappedCount(m), buildSubText(m, countries)) }
                }
                val diff = adapter.computeDiff(rows)
                Triple(baseMs, rows, diff)
            }
            if (isFinishing || isDestroyed) return@launch
            val (baseMs, rows, diff) = computed
            rebuildSportChips(baseMs)
            val hadFocus = list.focusedChild != null || currentFocus === filterBtn
            adapter.applyDiff(rows, diff)
            if (rows.isNotEmpty() && !hadFocus) {
                val firstIdx = rows.indexOfFirst { it is Row.Item }.coerceAtLeast(0)
                list.post { list.findViewHolderForAdapterPosition(firstIdx)?.itemView?.requestFocus() }
            }
            val emptyResult = rows.none { it is Row.Item }
            help.visibility = if (emptyResult) View.VISIBLE else View.GONE
            if (emptyResult) {
                help.text = if (p.onlyTeams) {
                    "Hoy y mañana no hay nada de lo que sigues. Pulsa «★ Lo que sigo» arriba para ver todos los partidos, o «Ver canal»."
                } else {
                    "No hay partidos para hoy ni mañana. Pulsa «Ver canal» para elegir uno de tu lista."
                }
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
                TvDialogs.showMessage(
                    this@MainActivity,
                    title = "Actualizaciones",
                    message = r.exceptionOrNull()?.let { "No he podido comprobarlo: ${it.message}" }
                        ?: "Ya tienes la última versión (${Updater.installedName(this@MainActivity)}).",
                )
            }
        }
    }

    private fun askUpdate(rel: Updater.Release) {
        TvDialogs.showMessage(
            this,
            title = "Nueva versión ${rel.versionName}",
            message = (rel.notes.ifBlank { "Hay una versión nueva de Sincro TV." }) +
                "\n\n¿La instalo ahora? Tus ajustes y canales se conservan.",
            positiveLabel = "Actualizar",
            onPositive = { startUpdate(rel) },
            negativeLabel = "Más tarde",
        )
    }

    private fun startUpdate(rel: Updater.Release) {
        if (!Updater.canInstall(this)) {
            TvDialogs.showMessage(
                this,
                title = "Falta un permiso",
                message = "Sincro TV necesita permiso para instalar apps desconocidas.\n\nActívalo en Ajustes → Mi Fire TV → Opciones para desarrolladores → Instalar apps desconocidas → Sincro TV.",
                positiveLabel = "Abrir ajustes",
                onPositive = {
                    if (!Updater.openInstallPermission(this)) {
                        TvDialogs.showMessage(
                            this,
                            title = "Permiso manual",
                            message = "Actívalo manualmente en Ajustes → Mi Fire TV → Opciones para desarrolladores.",
                        )
                    }
                },
                negativeLabel = "Cancelar",
            )
            return
        }
        val (dlg, setMsg) = TvDialogs.showProgress(this, "Descargando ${rel.versionName}… 0 %")
        scope.launch {
            val f = withContext(Dispatchers.IO) {
                runCatching {
                    Updater.download(this@MainActivity, rel) { pc ->
                        runOnUiThread { setMsg("Descargando ${rel.versionName}… $pc %") }
                    }
                }
            }
            TvDialogs.safeDismiss(dlg)
            f.onSuccess { Updater.install(this@MainActivity, it) }
                .onFailure {
                    TvDialogs.showMessage(
                        this@MainActivity,
                        title = "No se ha podido actualizar",
                        message = it.message ?: it.javaClass.simpleName,
                    )
                }
        }
    }

    // ---------- Selección de candidatos y apertura del reproductor ----------

    private class Cand(
        val site: String,
        val siteName: String,
        val ch: Channel,
        val score: Double,
        val spanish: Boolean,
        val preferredCountry: Boolean = false,
    )

    private fun stripCountryTag(name: String): String =
        name.replace(Regex("""\s*\[[^\]]+\]\s*$"""), "").trim()

    private fun enrichMatchWithAllChannels(m: Match): Match {
        if (m.eventUrl.isBlank()) return m
        val fetched = runCatching { LiveGuide.fetchEventStations(m.eventUrl) }.getOrDefault(emptyList())
        if (fetched.isEmpty()) return m
        return LiveGuide.mergeEventStations(m, fetched, Stations.idIndex(filesDir), Stations.countryIndex(filesDir))
    }

    private fun isSpanishCandidate(siteRef: String, siteName: String, ch: Channel?, countries: Map<String, String?>): Boolean {
        val stCountry = countries[siteRef] ?: Countries.ofStationName(siteName)
        if (stCountry == "16") return true
        if (ch != null && Countries.channelIs(ch.name, ch.group, "16") == true) return true
        return false
    }

    private fun candidatesFor(m: Match): List<Cand> {
        val countries = Stations.countryIndex(filesDir)
        val userCountries = app.prefs.countries.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
        val out = ArrayList<Cand>()
        val seenUrls = HashSet<String>()
        val unmapped = ArrayList<Triple<Int, String, Int>>()

        // 1. Ruta prioritaria: recoge TODOS los canales ya asignados (españoles + extranjeros de todos los países del evento)
        for ((i, name) in m.channels.withIndex()) {
            val ref = m.refs[i]
            val mapped = app.prefs.mappings(ref)
            val country = countries[ref] ?: Countries.ofStationName(name)
            val stEs = country == "16"
            val prefCountry = country != null && country in userCountries
            if (mapped.isNotEmpty()) {
                mapped.forEach { ch ->
                    if (seenUrls.add(ch.url)) {
                        val es = stEs || Countries.channelIs(ch.name, ch.group, "16") == true
                        out += Cand(ref, name, ch, 10.0, es, prefCountry)
                    }
                }
            } else {
                // Prioridad: 3 = España, 2 = países seleccionados en Ajustes, 1 = Europa/EE.UU. principales, 0 = resto
                val prio = when {
                    stEs -> 3
                    prefCountry -> 2
                    country in MAJOR_BACKUP_COUNTRIES -> 1
                    else -> 0
                }
                unmapped += Triple(i, name, prio)
            }
        }

        // 2. Añade además respaldos automáticos claros (AutoAssign.clearMatches) del resto de emisoras del partido
        //    para que el usuario disponga de decenas de alternativas internacionales si los principales fallan.
        if (unmapped.isNotEmpty() && out.size < MAX_EVENT_STREAMS && !app.playlist.isEmpty()) {
            val idx = app.playlist.index()
            val orderedUnmapped = unmapped.sortedByDescending { it.third }.take(32)
            for ((i, name, prio) in orderedUnmapped) {
                if (out.size >= MAX_EVENT_STREAMS) break
                val ref = m.refs[i]
                val country = countries[ref] ?: Countries.ofStationName(name)
                val queryName = stripCountryTag(name)
                val clear = AutoAssign.clearMatches(idx, queryName, country)
                if (clear.isNotEmpty()) {
                    val limitPerStation = if (prio >= 2) 5 else 3
                    var added = 0
                    for (ch in clear) {
                        if (seenUrls.add(ch.url)) {
                            out += Cand(ref, name, ch, 9.0, isSpanishCandidate(ref, name, ch, countries), prio >= 2)
                            if (++added >= limitPerStation || out.size >= MAX_EVENT_STREAMS) break
                        }
                    }
                }
            }
            // Si no hubo ninguna coincidencia clara ni asignada, prueba ranking difuso en las principales emisoras
            if (out.isEmpty()) {
                for ((i, name, prio) in orderedUnmapped.take(10)) {
                    val ref = m.refs[i]
                    val country = countries[ref] ?: Countries.ofStationName(name)
                    val queryName = stripCountryTag(name)
                    idx.rank(queryName, 1, countryId = country).firstOrNull()?.let { (ch, sc) ->
                        if (seenUrls.add(ch.url)) {
                            out += Cand(ref, name, ch, sc, isSpanishCandidate(ref, name, ch, countries), prio >= 2)
                        }
                    }
                }
            }
        }

        return out
            .sortedWith(
                compareByDescending<Cand> { it.score >= 10.0 && it.spanish }
                    .thenByDescending { it.score >= 10.0 }
                    .thenByDescending { it.spanish }
                    .thenByDescending { it.preferredCountry }
                    .thenByDescending { it.score }
                    .thenByDescending { Names.quality(it.ch.name, it.ch.group) },
            )
            .take(MAX_EVENT_STREAMS)
    }

    /** Ruta ultrarrápida (<5 ms, 0 red, 0 carga de índice de 54k canales): solo canales ya asignados del partido. */
    private fun mappedCandidatesFor(m: Match): List<Cand> {
        val countries = Stations.countryIndex(filesDir)
        val userCountries = app.prefs.countries.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
        val out = ArrayList<Cand>()
        val seenUrls = HashSet<String>()
        for ((i, name) in m.channels.withIndex()) {
            val ref = m.refs[i]
            val mapped = app.prefs.mappings(ref)
            if (mapped.isEmpty()) continue
            val country = countries[ref] ?: Countries.ofStationName(name)
            val stEs = country == "16"
            val prefCountry = country != null && country in userCountries
            for (ch in mapped) {
                if (seenUrls.add(ch.url)) {
                    val es = stEs || Countries.channelIs(ch.name, ch.group, "16") == true
                    out += Cand(ref, name, ch, 10.0, es, prefCountry)
                }
            }
        }
        return out.sortedWith(
            compareByDescending<Cand> { it.spanish }
                .thenByDescending { it.preferredCountry }
                .thenByDescending { Names.quality(it.ch.name, it.ch.group) },
        )
    }

    private fun onMatch(m: Match, forceChoose: Boolean) {
        if (forceChoose) { chooseManually(m, true); return }
        if (searching) return
        searching = true
        scope.launch {
            try {
                // 1. Vía instantánea (<50 ms): si el partido ya tiene canales asignados, abre el reproductor YA
                //    y deja que PlayerActivity cargue en segundo plano los 30-50 respaldos internacionales sin bloquear el arranque.
                val quickMapped = withContext(Dispatchers.IO) { mappedCandidatesFor(m) }
                if (quickMapped.isNotEmpty()) {
                    startActivity(
                        PlayerActivity.intent(
                            this@MainActivity,
                            quickMapped.map { it.ch },
                            quickMapped.map { it.site },
                            quickMapped.map { it.siteName },
                            m.title,
                            auto = false,
                            eventUrl = m.eventUrl,
                            eventChannels = m.channels,
                            eventChannelIds = m.channelIds,
                        ),
                    )
                    return@launch
                }

                // 2. Sin asignaciones previas: busca primero en los canales locales del partido (sin esperar red extra)
                val toast = Toast.makeText(this@MainActivity, "Buscando canales del partido…", Toast.LENGTH_SHORT).also { it.show() }
                try {
                    if (app.playlist.isEmpty()) {
                        withContext(Dispatchers.IO) { runCatching { app.playlist.ensureLoaded(app.prefs.m3u) } }
                    }
                    var fullMatch = m
                    var cands = withContext(Dispatchers.Default) { candidatesFor(fullMatch) }
                    // Solo si los canales locales no encontraron nada claro, consulta la ficha mundial del evento
                    if (cands.none { it.score >= 0.8 } && m.eventUrl.isNotBlank()) {
                        fullMatch = withContext(Dispatchers.IO) {
                            withTimeoutOrNull(3_000L) { enrichMatchWithAllChannels(m) } ?: m
                        }
                        if (fullMatch !== m) {
                            cands = withContext(Dispatchers.Default) { candidatesFor(fullMatch) }
                        }
                    }
                    toast.cancel()
                    val good = cands.filter { it.score >= 0.6 }.take(MAX_EVENT_STREAMS)
                    if (good.isNotEmpty() && good[0].score >= 0.8) {
                        startActivity(
                            PlayerActivity.intent(
                                this@MainActivity,
                                good.map { it.ch },
                                good.map { it.site },
                                good.map { it.siteName },
                                fullMatch.title,
                                auto = good[0].score < 10.0,
                                eventUrl = fullMatch.eventUrl,
                                eventChannels = fullMatch.channels,
                                eventChannelIds = fullMatch.channelIds,
                            ),
                        )
                    } else {
                        chooseManually(fullMatch, false, cands.firstOrNull()?.let { it.site to it.siteName })
                    }
                } catch (e: Throwable) {
                    toast.cancel()
                    throw e
                }
            } catch (e: Throwable) {
                Toast.makeText(this@MainActivity, "Error al abrir el evento: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            } finally {
                searching = false
            }
        }
    }

    private fun chooseManually(m: Match, forceChoose: Boolean, best: Pair<String, String>? = null) {
        if (best != null && !forceChoose) {
            openPicker(best.first, best.second, m.title)
            return
        }
        // Si el evento tiene ficha en Live Guide y aún no se ha cargado, trae todos los canales mundiales (~0,4 s)
        if (m.eventUrl.isNotBlank() && LiveGuide.cachedEventStations(m.eventUrl) == null) {
            val (dlg, _) = TvDialogs.showProgress(this, "Cargando todos los canales del partido…")
            scope.launch {
                val full = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(4_500L) { enrichMatchWithAllChannels(m) } ?: m
                }
                TvDialogs.safeDismiss(dlg)
                if (!isFinishing && !isDestroyed) showChannelChoicesDialog(full, forceChoose)
            }
            return
        }
        val enriched = if (m.eventUrl.isNotBlank()) enrichMatchWithAllChannels(m) else m
        showChannelChoicesDialog(enriched, forceChoose)
    }

    private fun showChannelChoicesDialog(m: Match, forceChoose: Boolean) {
        val refs = m.refs
        when {
            m.channels.isEmpty() -> openPicker(null, null, m.title)
            m.channels.size == 1 && !forceChoose -> openPicker(refs[0], m.channels[0], m.title)
            else -> {
                val countries = Stations.countryIndex(filesDir)
                val ordered = m.channels.indices.sortedWith(
                    compareByDescending<Int> { app.prefs.hasMapping(refs[it]) }
                        .thenByDescending { (countries[refs[it]] ?: Countries.ofStationName(m.channels[it])) == "16" },
                )
                val options = ordered.map { i ->
                    val s = m.channels[i]
                    val mp = app.prefs.mapping(refs[i])
                    TvDialogs.Option(
                        title = s,
                        subtitle = mp?.name ?: "Sin canal emparejado",
                        badge = if (mp != null) "✓ Asignado" else null,
                        badgeColor = Ui.OK,
                        selected = mp != null,
                    ) {
                        if (mp != null && !forceChoose) play(mp, m.title) else openPicker(refs[i], m.channels[i], m.title)
                    }
                }
                TvDialogs.showList(
                    this,
                    title = if (forceChoose) "Todos los canales (${options.size})" else "¿Qué canal? (${options.size})",
                    subtitle = m.title,
                    options = options,
                    widthDp = 620,
                )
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
        ui.removeCallbacks(bgRadioStop)
        ui.removeCallbacks(liveTick)
        ui.postDelayed(liveTick, 60_000L)
        updateNetButtonLabel()
        // Evita bloquear el hilo principal ni reconstruir la lista si no cambiaron las asignaciones
        scope.launch {
            val mc = withContext(Dispatchers.IO) { runCatching { app.prefs.mappingCount() }.getOrDefault(lastMappingCount) }
            if (isFinishing || isDestroyed) return@launch
            if (lastAll.isNotEmpty() && lastMappingCount != mc) {
                lastMappingCount = mc
                showMatches(lastAll)
            } else if (lastMappingCount < 0) {
                lastMappingCount = mc
            }
        }
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(liveTick)
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing) {
            ui.removeCallbacks(bgRadioStop)
            ui.postDelayed(bgRadioStop, 90_000L)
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
        ui.removeCallbacksAndMessages(null)
        renderJob?.cancel()
        scope.cancel()
        if (isFinishing) {
            app.onConfigChanged = null
            app.radio.stop()
            app.server?.stop(); app.server = null
            val t = thread(name = "vpn-shutdown") { runCatching { app.vpn.down() } }
            try { t.join(350) } catch (_: Exception) { }
        }
    }

    // ---------- Adapter con DiffUtil asíncrono y escudos ligeros ----------

    private sealed class Row {
        data class Section(val label: String, val live: Boolean) : Row()
        data class Item(val m: Match, val mine: Boolean, val live: Pair<Float, Int>?, val mapped: Int, val subText: String) : Row()
    }

    private inner class MatchAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        @Volatile private var items = listOf<Row>()

        fun computeDiff(newList: List<Row>): DiffUtil.DiffResult {
            val oldList = items
            return DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = oldList.size
                override fun getNewListSize() = newList.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean {
                    val a = oldList[o]; val b = newList[n]
                    return when {
                        a is Row.Section && b is Row.Section -> a.label.substringBefore('(') == b.label.substringBefore('(')
                        a is Row.Item && b is Row.Item -> a.m.date == b.m.date && a.m.time == b.m.time && a.m.title == b.m.title
                        else -> false
                    }
                }
                override fun areContentsTheSame(o: Int, n: Int) = oldList[o] == newList[n]
            })
        }

        fun applyDiff(newList: List<Row>, diff: DiffUtil.DiffResult) {
            items = newList
            diff.dispatchUpdatesTo(this)
        }

        fun submit(newList: List<Row>) {
            val diff = computeDiff(newList)
            applyDiff(newList, diff)
        }

        override fun getItemViewType(position: Int) = if (items[position] is Row.Section) 0 else 1

        inner class SecVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        inner class MatchVH(
            val row: LinearLayout,
            val time: TextView,
            val liveBadge: TextView,
            val progress: ProgressBar,
            val starView: TextView,
            val homeCrest: ImageView,
            val homeTitle: TextView,
            val vsSep: TextView,
            val awayCrest: ImageView,
            val awayTitle: TextView,
            val spacer: View,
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
            val topLine = ctx.hbox().apply { gravity = Gravity.CENTER_VERTICAL }
            val crestSize = ctx.dp(26)
            val starView = ctx.text(18f, Ui.STAR, bold = true).apply {
                text = "★"
                visibility = View.GONE
            }
            val homeCrest = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
            }
            val homeTitle = ctx.text(21f, bold = true).apply {
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            val vsSep = ctx.text(20f, Ui.MUTED, bold = true).apply {
                text = " – "
            }
            val awayCrest = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
            }
            val awayTitle = ctx.text(21f, bold = true).apply {
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            val spacer = View(ctx)
            val mappedBadge = ctx.badge("", Ui.OK).apply { visibility = View.GONE }
            topLine.addView(starView, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, ctx.dp(7), 0) })
            topLine.addView(homeCrest, lp(crestSize, crestSize).apply { setMargins(0, 0, ctx.dp(7), 0) })
            topLine.addView(homeTitle, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topLine.addView(vsSep, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topLine.addView(awayCrest, lp(crestSize, crestSize).apply { setMargins(0, 0, ctx.dp(7), 0) })
            topLine.addView(awayTitle, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            topLine.addView(spacer, lp(0, 1, 1f))
            topLine.addView(mappedBadge.margins(l = ctx.dp(8)))
            val sub = ctx.text(14.5f, Ui.MUTED).apply { maxLines = 2; setPadding(0, ctx.dp(3), 0, 0) }
            col.addView(topLine)
            col.addView(sub)
            row.addView(col, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return MatchVH(row, time, liveBadge, progress, starView, homeCrest, homeTitle, vsSep, awayCrest, awayTitle, spacer, mappedBadge, sub)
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
                    val ctx = h.row.context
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
                    h.starView.visibility = if (r.mine) View.VISIBLE else View.GONE
                    if (m.away.isNotBlank()) {
                        // Estrella (si favorito) + cada escudo junto a su propio equipo: ★ [homeCrest] Local – [awayCrest] Visitante
                        CrestLoader.load(h.homeCrest, m.homeLogo)
                        CrestLoader.load(h.awayCrest, m.awayLogo)
                        val maxTeamW = ctx.dp(270)
                        h.homeTitle.maxWidth = maxTeamW
                        (h.homeTitle.layoutParams as LinearLayout.LayoutParams).apply {
                            width = ViewGroup.LayoutParams.WRAP_CONTENT
                            weight = 0f
                        }
                        h.homeTitle.text = m.home
                        h.vsSep.visibility = View.VISIBLE
                        h.awayTitle.visibility = View.VISIBLE
                        h.awayTitle.maxWidth = maxTeamW
                        h.awayTitle.text = m.away
                        h.spacer.visibility = View.VISIBLE
                    } else {
                        CrestLoader.load(h.homeCrest, m.homeLogo.ifBlank { m.leagueLogo })
                        CrestLoader.load(h.awayCrest, "")
                        h.homeTitle.maxWidth = Int.MAX_VALUE
                        (h.homeTitle.layoutParams as LinearLayout.LayoutParams).apply {
                            width = 0
                            weight = 1f
                        }
                        h.homeTitle.text = m.home
                        h.vsSep.visibility = View.GONE
                        h.awayTitle.visibility = View.GONE
                        h.spacer.visibility = View.GONE
                    }
                    if (r.mapped > 0) {
                        h.mappedBadge.visibility = View.VISIBLE
                        h.mappedBadge.text = "✓ ${r.mapped}"
                    } else {
                        h.mappedBadge.visibility = View.GONE
                    }
                    h.sub.text = r.subText
                    h.row.setOnClickListener { onMatch(m, false) }
                    h.row.setOnLongClickListener { onMatch(m, true); true }
                }
            }
        }
    }

    companion object {
        private const val REQ_VPN = 1
        private const val MAX_EVENT_STREAMS = 50
        private val MAJOR_BACKUP_COUNTRIES = setOf(
            "16", "19", "17", "4", "18", "2", "10", "33", "6", "5", "15",
            "30", "1", "7", "42", "25", "24", "34", "31", "21", "22", "35", "44", "3",
        )
    }
}
