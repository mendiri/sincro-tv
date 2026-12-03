package es.sincro.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import es.sincro.tv.data.Channel
import es.sincro.tv.net.GluetunClient
import es.sincro.tv.net.Net
import es.sincro.tv.net.ProtonCatalog
import es.sincro.tv.player.DelayAudioProcessor
import es.sincro.tv.player.PlayerStateBus
import es.sincro.tv.player.VideoConfig
import es.sincro.tv.ui.Ui
import es.sincro.tv.ui.Ui.badge
import es.sincro.tv.ui.Ui.button
import es.sincro.tv.ui.Ui.dp
import es.sincro.tv.ui.Ui.hbox
import es.sincro.tv.ui.Ui.lp
import es.sincro.tv.ui.Ui.margins
import es.sincro.tv.ui.Ui.text
import es.sincro.tv.ui.Ui.vbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Reproductor IPTV + Radio sincronizada v2.0 (optimizado para Fire TV Stick 4K Max):
 * - Buffer configurable (DefaultLoadControl) y extractores MPEG-TS robustos.
 * - Auto Frame Rate 50 Hz / 60 Hz automático.
 * - 3 modos de audio: Solo radio / Radio + ambiente estadio / Solo tele.
 * - Cajón lateral interactivo (MENU o mantener OK): selector directo de canales, emisoras, buffer, AFR, stats y rotar VPN/Gluetun.
 * - Conectado al PlayerStateBus para control total desde el móvil (/mando).
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity(), PlayerStateBus.Controller {
    private val app get() = App.instance
    private val prefs get() = app.prefs
    private val scope = MainScope()
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var playerView: PlayerView
    private lateinit var center: TextView
    private lateinit var overlayBox: LinearLayout
    private lateinit var overlayTitle: TextView
    private lateinit var overlayChan: TextView
    private lateinit var overlayBadge: TextView
    private lateinit var overlayRadio: TextView
    private lateinit var radioBar: ProgressBar
    private lateinit var overlayNote: TextView
    private lateinit var overlayKeys: TextView
    private lateinit var statsView: TextView
    private lateinit var drawerScroll: ScrollView
    private lateinit var drawerContent: LinearLayout

    private var video: ExoPlayer? = null

    private lateinit var title: String
    private var chans = listOf<Channel>()
    private var sites = listOf<String>()
    private var siteNames = listOf<String>()
    private var chIdx = 0
    private var autoPicked = false

    private var candidates = listOf<String>()
    private var current = 0
    private var attempts = 0
    private val errors = mutableListOf<String>()

    // Tracking preciso de pausas/cortes (incluso con reconexión) para compensar la radio
    private var stallStartWallMs = 0L
    private var wasReady = false
    private var syncStart = 0L
    private var released = false
    private var pausedByLifecycle = false

    // Métricas técnicas en tiempo real
    private var vidW = 0
    private var vidH = 0
    private var vidFps = 0f
    private var vidCodec = ""
    private var audCodec = ""
    private var vidBitrateKbps = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Libera el índice de canales de RAM para evitar pausas de GC durante el vídeo
        app.playlist.trimMemory()

        title = intent.getStringExtra("title").orEmpty()
        val urls = intent.getStringArrayListExtra("urls").orEmpty()
        val names = intent.getStringArrayListExtra("names").orEmpty()
        val groups = intent.getStringArrayListExtra("groups").orEmpty()
        chans = urls.indices.map { Channel(names.getOrElse(it) { "" }, groups.getOrElse(it) { "" }, urls[it]) }
        sites = intent.getStringArrayListExtra("sites").orEmpty()
        siteNames = intent.getStringArrayListExtra("siteNames") ?: sites
        autoPicked = intent.getBooleanExtra("auto", false)
        candidates = VideoConfig.variantsOf(chans.firstOrNull()?.url.orEmpty(), prefs.preferredStreamExt)

        buildUi()
        PlayerStateBus.controller = this

        showOverlay(
            if (autoPicked && chans.size > 1) "Elegido automáticamente · ←/→ para ver los otros ${chans.size - 1} canales" else null,
            long = true,
        )

        scope.launch {
            if (prefs.networkMode != NetworkMode.DIRECT) {
                center.text = if (prefs.networkMode in setOf(NetworkMode.AUTO, NetworkMode.GLUETUN)) {
                    "Verificando ruta Gluetun / VPN…"
                } else {
                    "Conectando VPN…"
                }
                withContext(Dispatchers.IO) { runCatching { Net.prepare(app, forceCheck = false) } }
            }
            if (released) return@launch
            startVideo()
            applyAudioMix()
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(0xFF000000.toInt())
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        center = text(22f, color = 0xFFFFFFFF.toInt()).apply {
            gravity = Gravity.CENTER
            text = "Conectando…"
            setPadding(dp(48), 0, dp(48), 0)
            setShadowLayer(8f, 0f, 2f, 0xCC000000.toInt())
        }
        root.addView(center, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        // Panel flotante de estadísticas técnicas (arriba a la derecha)
        statsView = text(13f, color = 0xFFF5F3F8.toInt(), mono = true).apply {
            setBackgroundResource(R.drawable.stats_bg)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setLineSpacing(0f, 1.25f)
            visibility = if (prefs.showStats) View.VISIBLE else View.GONE
        }
        root.addView(
            statsView,
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(24), dp(36), 0)
            },
        )

        // OSD inferior (estética Inicio)
        overlayBox = vbox().apply {
            setBackgroundResource(R.drawable.overlay_bg)
            setPadding(dp(22), dp(14), dp(22), dp(14))
        }
        overlayNote = text(15f, Ui.ACCENT, bold = true).apply { visibility = View.GONE; setPadding(0, 0, 0, dp(6)) }
        overlayTitle = text(19f, Ui.FG, bold = true)

        val chanRow = hbox().apply { setPadding(0, dp(4), 0, dp(6)) }
        overlayChan = text(16f, Ui.FG)
        overlayBadge = badge("", Ui.ACCENT).apply { visibility = View.GONE }
        chanRow.addView(overlayChan, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        chanRow.addView(overlayBadge.margins(l = dp(10)))

        overlayRadio = text(15f, Ui.MUTED)
        radioBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressDrawable = GradientDrawable().apply {
                setColor(Ui.ACCENT)
                cornerRadius = dp(4).toFloat()
            }
        }
        overlayKeys = text(12.5f, Ui.MUTED).apply { setPadding(0, dp(8), 0, 0) }

        overlayBox.addView(overlayNote)
        overlayBox.addView(overlayTitle)
        overlayBox.addView(chanRow)
        overlayBox.addView(overlayRadio)
        overlayBox.addView(radioBar, lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(5)).apply { setMargins(0, dp(5), 0, 0) })
        overlayBox.addView(overlayKeys)

        root.addView(
            overlayBox,
            FrameLayout.LayoutParams(dp(720), -2, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(dp(44), 0, dp(44), dp(28))
            },
        )

        // Cajón lateral de controles (MENU o mantener OK)
        drawerContent = vbox().apply { setPadding(dp(20), dp(22), dp(20), dp(28)) }
        drawerScroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.drawer_bg)
            visibility = View.GONE
            addView(drawerContent)
        }
        root.addView(drawerScroll, FrameLayout.LayoutParams(dp(400), -1, Gravity.END))

        setContentView(root)
    }

    // ---------- Motor de vídeo ----------

    private val loadTimeout = Runnable { fail("el canal no responde") }

    private val statsTicker = object : Runnable {
        override fun run() {
            if (released) return
            if (prefs.showStats) {
                statsView.visibility = View.VISIBLE
                statsView.text = formatStatsText()
            } else {
                statsView.visibility = View.GONE
            }
            if (overlayBox.visibility == View.VISIBLE && prefs.audioMixMode != AudioMixMode.TV_ONLY) {
                refreshRadioBar()
            }
            ui.postDelayed(this, 1000)
        }
    }

    private fun startVideo() {
        video?.release()
        val player = VideoConfig.buildExoPlayer(this, prefs.bufferProfile, app.playlist.userAgent)
        video = player
        playerView.player = player
        player.volume = tvVolumeForCurrentMix()

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        ui.removeCallbacks(loadTimeout)
                        center.visibility = View.GONE
                        attempts = 0
                        // Recordar extensión que funciona y asignación
                        val okUrl = candidates.getOrNull(current).orEmpty()
                        val ext = VideoConfig.detectExt(okUrl)
                        if (ext.isNotBlank()) prefs.preferredStreamExt = ext
                        sites.getOrNull(chIdx)?.takeIf { it.isNotBlank() }?.let { prefs.rememberIfEmpty(it, chans[chIdx]) }

                        // Compensación automática de cortes (incluye reconexiones)
                        if (stallStartWallMs > 0L) {
                            val stalled = (SystemClock.elapsedRealtime() - stallStartWallMs) / 1000f
                            stallStartWallMs = 0L
                            if (stalled >= 0.6f && prefs.autoAdjust && prefs.audioMixMode != AudioMixMode.TV_ONLY) {
                                changeDelay(stalled, "Corte de ${fmtSec(stalled)} s: radio reajustada automáticamente")
                            }
                        }
                        wasReady = true
                    }
                    Player.STATE_BUFFERING -> {
                        if (wasReady && stallStartWallMs == 0L) {
                            stallStartWallMs = SystemClock.elapsedRealtime()
                        }
                    }
                    Player.STATE_ENDED -> fail("el canal ha dejado de emitir")
                    else -> {}
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                vidW = videoSize.width
                vidH = videoSize.height
            }

            override fun onTracksChanged(tracks: Tracks) {
                for (g in tracks.groups) {
                    if (!g.isSelected) continue
                    for (i in 0 until g.length) {
                        if (!g.isTrackSelected(i)) continue
                        val f = g.getTrackFormat(i)
                        if (f.sampleMimeType?.startsWith("video/") == true) {
                            if (f.frameRate != Format.NO_VALUE.toFloat() && f.frameRate > 1f) {
                                vidFps = f.frameRate
                                if (prefs.autoFrameRate) VideoConfig.applyAutoFrameRate(this@PlayerActivity, vidFps)
                            }
                            vidCodec = (f.sampleMimeType ?: "").removePrefix("video/")
                            if (f.bitrate > 0) vidBitrateKbps = f.bitrate / 1000
                        } else if (f.sampleMimeType?.startsWith("audio/") == true) {
                            audCodec = (f.sampleMimeType ?: "").removePrefix("audio/")
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val code = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                fail(if (code != null) "HTTP $code" else error.errorCodeName.removePrefix("ERROR_CODE_").lowercase())
            }
        })

        ui.removeCallbacks(statsTicker)
        ui.post(statsTicker)
        load()
    }

    private fun load() {
        val p = video ?: return
        val url = candidates.getOrNull(current) ?: return
        center.visibility = View.VISIBLE
        center.text = if (attempts == 0 && current == 0) "Cargando ${chans.getOrNull(chIdx)?.name ?: "canal"}…"
        else "Probando alternativa (${current + 1}/${candidates.size})…"
        val b = MediaItem.Builder().setUri(url)
        if (url.contains(".m3u8", true)) b.setMimeType(MimeTypes.APPLICATION_M3U8)
        p.setMediaItem(b.build())
        p.prepare()
        p.playWhenReady = true
        ui.removeCallbacks(loadTimeout)
        // Timeout rápido (9 s) en el primer intento para failover ágil; 16 s en reconexión
        ui.postDelayed(loadTimeout, if (wasReady) 16_000L else 9_000L)
    }

    private fun fail(reason: String) {
        if (released) return
        ui.removeCallbacks(loadTimeout)
        val p = video ?: return
        p.stop()
        if (wasReady) {
            // Conservamos stallStartWallMs para ajustar la radio cuando vuelva la imagen!
            if (stallStartWallMs == 0L) stallStartWallMs = SystemClock.elapsedRealtime()
            wasReady = false
            center.visibility = View.VISIBLE
            center.text = "Corte de señal ($reason). Reconectando…"
            ui.postDelayed({ if (!released) load() }, 1800)
            return
        }
        errors += "${shortUrl(candidates[current])}: $reason"
        attempts++
        current = (current + 1) % candidates.size
        if (attempts >= candidates.size && chIdx + 1 < chans.size) {
            val bad = chans[chIdx].name
            chIdx++
            candidates = VideoConfig.variantsOf(chans[chIdx].url, prefs.preferredStreamExt)
            current = 0; attempts = 0; stallStartWallMs = 0L
            showOverlay("«$bad» no responde. Saltando a «${chans[chIdx].name}»", long = true)
            ui.postDelayed({ if (!released) load() }, 600)
            return
        }
        if (attempts >= candidates.size) {
            center.visibility = View.VISIBLE
            center.text = "No se puede abrir este canal.\n\n" + errors.takeLast(3).joinToString("\n") +
                "\n\nPulsa MENU para cambiar de canal o rotar la VPN / Gluetun."
            return
        }
        ui.postDelayed({ if (!released) load() }, 500)
    }

    private fun shortUrl(u: String) =
        u.replace(Regex("/live/[^/]+/[^/]+/"), "/live/…/").replace(Regex("//([^/]+)/[^/]+/[^/]+/(\\d+)$"), "//$1/…/$2")

    // ---------- Audio y Radio ----------

    private fun tvVolumeForCurrentMix(): Float = when (prefs.audioMixMode) {
        AudioMixMode.RADIO_ONLY -> 0f
        AudioMixMode.RADIO_AMBIENT -> prefs.ambientVolume
        AudioMixMode.TV_ONLY -> 1f
    }

    private fun applyAudioMix() {
        val mode = prefs.audioMixMode
        video?.volume = tvVolumeForCurrentMix()
        if (mode == AudioMixMode.TV_ONLY) {
            app.radio.setVolume(0f)
        } else {
            app.startRadio()
            app.radio.setVolume(mode.radioVolume)
        }
    }

    private fun changeDelay(diff: Float, note: String? = null) {
        val v = ((prefs.delay + diff) * 10).roundToInt() / 10f
        setDelayInternal(v, note)
    }

    private fun setDelayInternal(sec: Float, note: String? = null) {
        prefs.delay = sec.coerceIn(0f, DelayAudioProcessor.MAX_SEC - 5f)
        app.radio.setDelay(prefs.delay)
        showOverlay(note)
    }

    private fun cycleAudio() {
        prefs.audioMixMode = prefs.audioMixMode.next()
        applyAudioMix()
        showOverlay("Audio: ${prefs.audioMixMode.label}")
    }

    private fun syncTapInternal() {
        if (prefs.audioMixMode == AudioMixMode.TV_ONLY) {
            showOverlay("Activa la radio primero (▶❚❚)")
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (syncStart == 0L || now - syncStart > 90_000) {
            syncStart = now
            showOverlay("Sincronizando: pulsa OK otra vez cuando lo VEAS en la tele", long = true)
        } else {
            val d = (now - syncStart) / 1000f
            syncStart = 0
            changeDelay(d, "Radio retrasada ${fmtSec(d)} s más")
        }
    }

    private fun switchToChannel(idx: Int) {
        if (chans.isEmpty()) return
        val target = ((idx % chans.size) + chans.size) % chans.size
        ui.removeCallbacks(loadTimeout)
        chIdx = target
        candidates = VideoConfig.variantsOf(chans[chIdx].url, prefs.preferredStreamExt)
        current = 0; attempts = 0; wasReady = false; stallStartWallMs = 0L
        errors.clear()
        video?.stop()
        load()
        showOverlay()
    }

    // ---------- Cajón lateral de controles ----------

    private fun isDrawerOpen() = drawerScroll.visibility == View.VISIBLE

    private fun toggleDrawer() {
        if (isDrawerOpen()) {
            drawerScroll.visibility = View.GONE
            showOverlay()
        } else {
            rebuildDrawer()
            drawerScroll.visibility = View.VISIBLE
            overlayBox.visibility = View.GONE
            drawerScroll.post {
                for (i in 0 until drawerContent.childCount) {
                    val v = drawerContent.getChildAt(i)
                    if (v.isFocusable) { v.requestFocus(); break }
                }
            }
        }
    }

    private fun rebuildDrawer() {
        drawerContent.removeAllViews()
        fun section(t: String) {
            drawerContent.addView(text(12.5f, Ui.MUTED, bold = true).apply { text = t.uppercase(); setPadding(dp(4), dp(14), 0, dp(6)) })
        }
        fun item(label: String, onClick: () -> Unit) {
            val b = button(label, compact = true) { onClick() }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
            drawerContent.addView(b, lp().apply { setMargins(0, dp(3), 0, dp(3)) })
        }

        drawerContent.addView(text(20f, Ui.FG, bold = true).apply { text = "Controles en directo" })
        drawerContent.addView(text(12.5f, Ui.MUTED).apply { text = Net.activeRouteLabel(app) })

        if (chans.size > 1) {
            section("Canales de este partido (${chans.size})")
            chans.forEachIndexed { idx, ch ->
                val mark = if (idx == chIdx) "▶ " else "   "
                val q = ch.qualityBadge()?.let { " [$it]" } ?: ""
                item("$mark${ch.name}$q") {
                    drawerScroll.visibility = View.GONE
                    switchToChannel(idx)
                }
            }
        }

        section("Audio")
        for (m in AudioMixMode.values()) {
            val mark = if (prefs.audioMixMode == m) "✓ " else "   "
            item("$mark${m.label}") {
                prefs.audioMixMode = m
                applyAudioMix()
                rebuildDrawer()
            }
        }

        section("Emisora de radio")
        for (pr in RadioPreset.BUILTIN) {
            val mark = if (prefs.radioUrl == pr.url) "✓ " else "   "
            item("$mark${pr.name}") {
                switchRadio(pr.name, pr.url)
                rebuildDrawer()
            }
        }

        section("Vídeo y anti-tirones")
        for (bp in BufferProfile.values()) {
            val mark = if (prefs.bufferProfile == bp) "✓ " else "   "
            item("${mark}Buffer: ${bp.label}") {
                setBufferProfile(bp)
                rebuildDrawer()
            }
        }
        item((if (prefs.autoFrameRate) "✓ " else "   ") + "Auto Frame Rate (50/60 Hz)") {
            toggleAfr()
            rebuildDrawer()
        }
        item((if (prefs.showStats) "✓ " else "   ") + "Estadísticas técnicas") {
            toggleStats()
            rebuildDrawer()
        }

        section("Red y VPN")
        item("🌍 Elegir país Proton VPN…") {
            drawerScroll.visibility = View.GONE
            openProtonPickerLive()
        }
        for (srv in prefs.recentProtonServers().take(4)) {
            val active = !Net.viaRaspberry && prefs.activeVpnProfileId == "proton:${srv.name}"
            item((if (active) "🔒 " else "⚡ ") + srv.fullLabel) {
                drawerScroll.visibility = View.GONE
                connectProtonServerLive(srv)
            }
        }
        if (prefs.proxy.isNotBlank()) {
            if (!Net.viaRaspberry) {
                item("🌐 Volver a Raspberry (Gluetun)") {
                    drawerScroll.visibility = View.GONE
                    switchToGluetunLive()
                }
            }
            item("🔄 Rotar túnel Gluetun (Raspberry)") {
                drawerScroll.visibility = View.GONE
                rotateGluetunLive()
            }
        }
        val profiles = prefs.vpnProfiles()
        for (pr in profiles) {
            val active = !Net.viaRaspberry && prefs.activeVpnProfileId == pr.id
            val mark = if (active) "🔒 " else "   "
            item("${mark}Perfil .conf: ${pr.name}") {
                drawerScroll.visibility = View.GONE
                switchWireGuardLive(pr)
            }
        }
        item("✕ Cerrar menú") { toggleDrawer() }
    }

    private fun switchToGluetunLive() {
        showOverlay("Cambiando a Raspberry (Gluetun)…", long = true)
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                prefs.networkMode = NetworkMode.AUTO
                Net.prepare(app, forceCheck = true)
            }
            if (released) return@launch
            showOverlay(err ?: "Conectado por ${Net.activeRouteLabel(app)}", long = true)
            reloadVideoForNewNetwork()
        }
    }

    private fun openProtonPickerLive() {
        if (prefs.protonBaseConf() == null) {
            showOverlay("Sube un fichero .conf de Proton en Ajustes para usar el selector de países", long = true)
            return
        }
        showOverlay("Cargando países de Proton VPN…", long = true)
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { ProtonCatalog.load(filesDir) } }
            if (released) return@launch
            res.onFailure { showOverlay("Error catálogo Proton: ${it.message}", long = true) }
                .onSuccess { servers ->
                    val countries = ProtonCatalog.countries(servers)
                    val labels = countries.map { "${it.labelEs} (${it.count})" }.toTypedArray()
                    AlertDialog.Builder(this@PlayerActivity, Ui.DIALOG)
                        .setTitle("Proton VPN · Elige país")
                        .setItems(labels) { _, i ->
                            val c = countries[i]
                            connectFastestInCountryLive(servers, c)
                        }
                        .setNegativeButton("Cancelar", null)
                        .show()
                }
        }
    }

    private fun connectFastestInCountryLive(all: List<ProtonCatalog.Server>, country: ProtonCatalog.CountrySummary) {
        showOverlay("Buscando servidor más rápido en ${country.labelEs}…", long = true)
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                val picked = ProtonCatalog.pickFastestInCountry(all, country.country) ?: return@withContext "Sin servidores en ${country.labelEs}" to false
                val (srv, ms) = picked
                prefs.selectProtonServer(srv)
                prefs.networkMode = NetworkMode.WIREGUARD
                val err = Net.prepare(app, forceCheck = true)
                if (err != null) "Error VPN: $err" to false
                else ("Conectado a ${srv.fullLabel}" + if (ms > 0) " ($ms ms)" else "") to true
            }
            if (released) return@launch
            showOverlay(res.first, long = true)
            if (res.second) reloadVideoForNewNetwork()
        }
    }

    private fun connectProtonServerLive(srv: ProtonCatalog.Server) {
        showOverlay("Conectando a ${srv.fullLabel}…", long = true)
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                prefs.selectProtonServer(srv)
                prefs.networkMode = NetworkMode.WIREGUARD
                Net.prepare(app, forceCheck = true)
            }
            if (released) return@launch
            if (err == null) {
                showOverlay("Conectado a ${srv.fullLabel}", long = true)
                reloadVideoForNewNetwork()
            } else {
                showOverlay("Error VPN: $err", long = true)
            }
        }
    }

    private fun rotateGluetunLive() {
        showOverlay("Reiniciando túnel VPN en Gluetun…", long = true)
        scope.launch {
            val st = withContext(Dispatchers.IO) {
                val r = GluetunClient.restartTunnel(prefs.proxy, prefs.gluetunControl, prefs.gluetunApiKey)
                Net.prepare(app, forceCheck = true)
                r
            }
            if (released) return@launch
            if (st.controlReachable && st.vpnRunning) {
                showOverlay("Gluetun reconectado: ${st.summary()}", long = true)
                reloadVideoForNewNetwork()
            } else {
                showOverlay(st.error ?: "No se pudo rotar Gluetun", long = true)
            }
        }
    }

    private fun switchWireGuardLive(profile: VpnProfile) {
        showOverlay("Cambiando a ${profile.name}…", long = true)
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                prefs.selectVpnProfile(profile.id)
                prefs.networkMode = NetworkMode.WIREGUARD
                Net.prepare(app, forceCheck = true)
            }
            if (released) return@launch
            if (err == null) {
                showOverlay("Conectado a ${profile.name}", long = true)
                reloadVideoForNewNetwork()
            } else {
                showOverlay("Error VPN: $err", long = true)
            }
        }
    }

    // ---------- Mando Fire TV ----------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK && isDrawerOpen()) {
            toggleDrawer()
            return true
        }
        if (isDrawerOpen()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_MENU) {
                toggleDrawer()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_CHANNEL_DOWN -> if (event.repeatCount == 0) {
                if (chans.size < 2) showOverlay("Este partido solo tiene un canal") else switchToChannel(chIdx - 1)
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_CHANNEL_UP -> if (event.repeatCount == 0) {
                if (chans.size < 2) showOverlay("Este partido solo tiene un canal") else switchToChannel(chIdx + 1)
            }
            KeyEvent.KEYCODE_DPAD_UP -> if (prefs.audioMixMode != AudioMixMode.TV_ONLY) changeDelay(0.5f) else showOverlay()
            KeyEvent.KEYCODE_DPAD_DOWN -> if (prefs.audioMixMode != AudioMixMode.TV_ONLY) changeDelay(-0.5f) else showOverlay()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (prefs.audioMixMode != AudioMixMode.TV_ONLY) changeDelay(5f) else showOverlay()
            KeyEvent.KEYCODE_MEDIA_REWIND -> if (prefs.audioMixMode != AudioMixMode.TV_ONLY) changeDelay(-5f) else showOverlay()
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.repeatCount == 0) syncTapInternal()
                else if (event.repeatCount == 5) toggleDrawer() // pulsación larga abre el cajón
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE ->
                if (event.repeatCount == 0) cycleAudio()
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> if (event.repeatCount == 0) toggleDrawer()
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    // ---------- OSD y estadísticas ----------

    private val hideOverlay = Runnable { overlayBox.visibility = View.GONE }

    private fun refreshRadioBar() {
        val saved = app.radio.historySeconds()
        val delay = prefs.delay
        val pct = if (delay <= 0.1f) 100 else ((saved / delay) * 100f).toInt().coerceIn(0, 100)
        radioBar.progress = pct
    }

    private fun showOverlay(note: String? = null, long: Boolean = false) {
        if (isDrawerOpen()) return
        if (note != null) {
            overlayNote.text = note
            overlayNote.visibility = View.VISIBLE
        } else {
            overlayNote.visibility = View.GONE
        }
        overlayTitle.text = title
        val ch = chans.getOrNull(chIdx)
        val site = siteNames.getOrNull(chIdx)?.takeIf { it.isNotBlank() }
        overlayChan.text = if (ch != null) {
            "Canal ${chIdx + 1}/${chans.size}: ${ch.name}" + (site?.let { " ($it)" } ?: "")
        } else ""
        val q = ch?.qualityBadge()
        if (q != null) {
            overlayBadge.text = q
            overlayBadge.visibility = View.VISIBLE
        } else {
            overlayBadge.visibility = View.GONE
        }

        if (prefs.audioMixMode != AudioMixMode.TV_ONLY) {
            val saved = app.radio.historySeconds()
            val waiting = if (app.radio.status == "en directo" && saved < prefs.delay) {
                " · suena en ${fmtSec(prefs.delay - saved)} s"
            } else ""
            overlayRadio.text = "📻 ${prefs.radioName} (${app.radio.status}) · retardo ${fmtSec(prefs.delay)} s · ${prefs.audioMixMode.label}$waiting"
            radioBar.visibility = View.VISIBLE
            refreshRadioBar()
        } else {
            overlayRadio.text = "📺 Sonido de la tele  ·  ${Net.activeRouteLabel(app)}"
            radioBar.visibility = View.GONE
        }
        overlayKeys.text = "←/→ canal   ↑/↓ ±0,5 s   ⏪/⏩ ±5 s   OK×2 sincro   ▶❚❚ audio   ≡ menú/VPN"

        overlayBox.visibility = View.VISIBLE
        ui.removeCallbacks(hideOverlay)
        ui.postDelayed(hideOverlay, if (long) 8000 else 4500)
    }

    private fun formatStatsText(): String {
        val bufSec = video?.let { ((it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) / 1000f) } ?: 0f
        val hz = VideoConfig.currentRefreshRate(this)
        val res = if (vidW > 0) "${vidW}×${vidH}" else "—"
        val fps = if (vidFps > 0f) String.format("%.1f fps", vidFps) else "—"
        val hzStr = if (hz > 0f) String.format("%.0f Hz", hz) else "—"
        val br = if (vidBitrateKbps > 0) "${vidBitrateKbps} kbps" else "—"
        return buildString {
            appendLine("$res · $fps → $hzStr  (AFR ${if (prefs.autoFrameRate) "ON" else "OFF"})")
            appendLine("Códecs: ${vidCodec.ifBlank { "—" }} / ${audCodec.ifBlank { "—" }} · $br")
            appendLine("Buffer: ${fmtSec(bufSec)} s (${prefs.bufferProfile.id}) · Radio hist: ${fmtSec(app.radio.historySeconds())} s")
            append("Red: ${Net.activeRouteLabel(app)}")
        }
    }

    // ---------- Implementación de PlayerStateBus.Controller (control desde el móvil) ----------

    override fun currentSnapshot(): PlayerStateBus.Snapshot {
        val bufSec = video?.let { ((it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) / 1000f) } ?: 0f
        return PlayerStateBus.Snapshot(
            playing = !released,
            title = title,
            channels = chans,
            channelIndex = chIdx,
            radioName = prefs.radioName,
            radioUrl = prefs.radioUrl,
            radioStatus = app.radio.status,
            delaySec = prefs.delay,
            historySec = app.radio.historySeconds(),
            audioMix = prefs.audioMixMode,
            bufferProfile = prefs.bufferProfile,
            autoFrameRate = prefs.autoFrameRate,
            showStats = prefs.showStats,
            syncWaiting = syncStart != 0L,
            stats = PlayerStateBus.Stats(
                width = vidW,
                height = vidH,
                fps = vidFps,
                displayHz = VideoConfig.currentRefreshRate(this),
                videoCodec = vidCodec,
                audioCodec = audCodec,
                bitrateKbps = vidBitrateKbps,
                bufferSec = bufSec,
                route = Net.activeRouteLabel(app),
            ),
        )
    }

    override fun adjustDelay(deltaSec: Float) = runOnUiThread { changeDelay(deltaSec) }
    override fun setDelayExact(sec: Float) = runOnUiThread { setDelayInternal(sec, "Retardo: ${fmtSec(sec)} s") }
    override fun syncTap() = runOnUiThread { syncTapInternal() }
    override fun setAudioMix(mode: AudioMixMode) = runOnUiThread {
        prefs.audioMixMode = mode
        applyAudioMix()
        showOverlay("Audio: ${mode.label}")
    }
    override fun selectChannel(index: Int) = runOnUiThread { switchToChannel(index) }
    override fun switchRadio(name: String, url: String) = runOnUiThread {
        prefs.radioName = name
        prefs.radioUrl = url
        if (prefs.audioMixMode == AudioMixMode.TV_ONLY) prefs.audioMixMode = AudioMixMode.RADIO_ONLY
        app.radio.setDelay(prefs.delay)
        app.radio.switchStation(url, Http.UA)
        applyAudioMix()
        showOverlay("Emisora: $name", long = true)
    }
    override fun setBufferProfile(profile: BufferProfile) = runOnUiThread {
        prefs.bufferProfile = profile
        showOverlay("Buffer cambiado a ${profile.label}. Recargando…", long = true)
        reloadVideoForNewNetwork()
    }
    override fun toggleAfr() = runOnUiThread {
        prefs.autoFrameRate = !prefs.autoFrameRate
        if (prefs.autoFrameRate && vidFps > 1f) VideoConfig.applyAutoFrameRate(this, vidFps)
        else VideoConfig.resetFrameRate(this)
        showOverlay("Auto Frame Rate: ${if (prefs.autoFrameRate) "activado" else "desactivado"}")
    }
    override fun toggleStats() = runOnUiThread {
        prefs.showStats = !prefs.showStats
        statsView.visibility = if (prefs.showStats) View.VISIBLE else View.GONE
    }
    override fun reloadVideoForNewNetwork() = runOnUiThread {
        if (released) return@runOnUiThread
        wasReady = false
        attempts = 0
        current = 0
        startVideo()
    }

    // ---------- Ciclo de vida ----------

    override fun onStart() {
        super.onStart()
        if (pausedByLifecycle && !released) {
            pausedByLifecycle = false
            video?.playWhenReady = true
            applyAudioMix()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing) {
            // Pausa limpia ante avisos temporales del sistema sin cerrar el partido
            pausedByLifecycle = true
            video?.playWhenReady = false
            app.radio.setVolume(0f)
        } else {
            releaseAll()
        }
    }

    private fun releaseAll() {
        if (released) return
        released = true
        if (PlayerStateBus.controller === this) PlayerStateBus.controller = null
        ui.removeCallbacksAndMessages(null)
        scope.cancel()
        VideoConfig.resetFrameRate(this)
        playerView.player = null
        video?.release()
        video = null
        app.radio.setVolume(0f) // sigue grabando en silencio para el próximo canal
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseAll()
    }

    companion object {
        fun intent(ctx: Context, ch: Channel, title: String) =
            intent(ctx, listOf(ch), emptyList(), emptyList(), title, false)

        fun intent(
            ctx: Context,
            chans: List<Channel>,
            sites: List<String>,
            siteNames: List<String>,
            title: String,
            auto: Boolean,
        ): Intent = Intent(ctx, PlayerActivity::class.java)
            .putStringArrayListExtra("urls", ArrayList(chans.map { it.url }))
            .putStringArrayListExtra("names", ArrayList(chans.map { it.name }))
            .putStringArrayListExtra("groups", ArrayList(chans.map { it.group }))
            .putStringArrayListExtra("sites", ArrayList(sites))
            .putStringArrayListExtra("siteNames", ArrayList(siteNames))
            .putExtra("title", title)
            .putExtra("auto", auto)
    }
}
