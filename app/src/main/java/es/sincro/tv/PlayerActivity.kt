package es.sincro.tv

import android.app.Activity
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
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import es.sincro.tv.data.AutoAssign
import es.sincro.tv.data.Channel
import es.sincro.tv.data.Countries
import es.sincro.tv.data.LiveGuide
import es.sincro.tv.data.Match
import es.sincro.tv.data.Names
import es.sincro.tv.data.Stations
import es.sincro.tv.net.GluetunClient
import es.sincro.tv.net.Net
import es.sincro.tv.net.ProtonCatalog
import es.sincro.tv.player.DelayAudioProcessor
import es.sincro.tv.player.PlayerStateBus
import es.sincro.tv.player.StreamWatchdog
import es.sincro.tv.player.VideoConfig
import es.sincro.tv.player.VoiceCompressorProcessor
import es.sincro.tv.ui.CrestLoader
import es.sincro.tv.ui.TvDialogs
import es.sincro.tv.ui.Ui
import es.sincro.tv.ui.Ui.badge
import es.sincro.tv.ui.Ui.button
import es.sincro.tv.ui.Ui.dp
import es.sincro.tv.ui.Ui.hbox
import es.sincro.tv.ui.Ui.lp
import es.sincro.tv.ui.Ui.margins
import es.sincro.tv.ui.Ui.text
import es.sincro.tv.ui.Ui.vbox
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Reproductor IPTV + Radio sincronizada v3.2:
 * - Watchdog de imagen congelada con fallback automático a decodificador software.
 * - Cambio de canal ↑ sube (+1) / ↓ baja (-1) con protección anti-rebote y cancelación asíncrona de sockets.
 * - Cambio de país directo en Gluetun (Raspberry Pi) y diálogos nativos 10-foot UI (TvDialogs).
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity(), PlayerStateBus.Controller {
    private val app get() = App.instance
    private val prefs get() = app.prefs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, _ -> })
    private val ui = Handler(Looper.getMainLooper())
    private val watchdog = StreamWatchdog()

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
    private lateinit var quickBarScroll: HorizontalScrollView
    private lateinit var quickBar: LinearLayout
    private lateinit var btnChannels: Button
    private lateinit var btnAudioTrack: Button
    private lateinit var btnAudioMix: Button
    private lateinit var btnCompressor: Button
    private lateinit var btnSync: Button
    private lateinit var btnStation: Button
    private lateinit var btnMore: Button

    private lateinit var statsView: TextView
    private lateinit var drawerScroll: ScrollView
    private lateinit var drawerContent: LinearLayout

    private var video: ExoPlayer? = null
    private var streamUserAgent: String = Http.UA
    private val tvCompressor = VoiceCompressorProcessor()

    private lateinit var title: String
    private var chans = listOf<Channel>()
    private var sites = listOf<String>()
    private var siteNames = listOf<String>()
    private var eventUrl: String = ""
    private var eventChannels = listOf<String>()
    private var eventChannelIds = listOf<String>()
    private var chIdx = 0
    private var autoPicked = false

    private var candidates = listOf<String>()
    private var current = 0
    private var attempts = 0
    private var sameUrlRecoveries = 0
    private val errors = mutableListOf<String>()

    private var stallStartWallMs = 0L
    private var wasReady = false
    private var syncStart = 0L
    private var released = false
    private var finishingFast = false
    private var pausedByLifecycle = false
    private var afrApplied = false
    private var quickBarActive = false
    private var forceSoftwareVideo = false
    private var lastChannelSwitchMs = 0L

    // Doble toque en ⏪ / ⏩: 1 toque = ±0,5 s; 2 toques rápidos (<420 ms) = ±5,0 s exactos (+4,5 s extra)
    private var lastSeekKeyCode = 0
    private var lastSeekTapMs = 0L

    // Pistas de audio multiaudio detectadas en el stream actual
    private var audioTracks: List<PlayerStateBus.AudioTrackInfo> = emptyList()

    // Métricas técnicas
    private var vidW = 0
    private var vidH = 0
    private var vidFps = 0f
    private var vidCodec = ""
    private var audCodec = ""
    private var vidBitrateKbps = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        CrestLoader.trimMemory()
        forceSoftwareVideo = prefs.softwareVideoDecoder
        tvCompressor.mode = prefs.audioCompressor
        app.radio.setCompressor(prefs.audioCompressor)

        title = intent.getStringExtra("title").orEmpty()
        val urls = intent.getStringArrayListExtra("urls").orEmpty()
        val names = intent.getStringArrayListExtra("names").orEmpty()
        val groups = intent.getStringArrayListExtra("groups").orEmpty()
        chans = urls.indices.map { Channel(names.getOrElse(it) { "" }, groups.getOrElse(it) { "" }, urls[it]) }
        sites = intent.getStringArrayListExtra("sites").orEmpty()
        siteNames = intent.getStringArrayListExtra("siteNames") ?: sites
        eventUrl = intent.getStringExtra("eventUrl").orEmpty()
        eventChannels = intent.getStringArrayListExtra("eventChannels").orEmpty()
        eventChannelIds = intent.getStringArrayListExtra("eventChannelIds").orEmpty()
        autoPicked = intent.getBooleanExtra("auto", false)
        candidates = VideoConfig.variantsOf(chans.firstOrNull()?.url.orEmpty(), prefs.preferredStreamExt)
        if (eventUrl.isBlank()) app.playlist.trimMemory()

        buildUi()
        PlayerStateBus.controller = this

        showOverlay(
            if (autoPicked && chans.size > 1) "Elegido automáticamente · ↑/↓ otros ${chans.size - 1} canales · → lista · ← multiaudio" else null,
            long = true,
            interactive = false,
        )

        scope.launch {
            streamUserAgent = withContext(Dispatchers.IO) { runCatching { app.playlist.userAgent }.getOrDefault(Http.UA) }
            if (prefs.networkMode != NetworkMode.DIRECT) {
                center.text = if (prefs.networkMode in setOf(NetworkMode.AUTO, NetworkMode.GLUETUN)) {
                    "Verificando ruta Gluetun / VPN…"
                } else {
                    "Conectando VPN…"
                }
                withContext(Dispatchers.IO) { runCatching { Net.prepare(app, forceCheck = false) } }
            }
            if (released || finishingFast || isFinishing || isDestroyed) return@launch
            startVideo()
            applyAudioMix()
            if (eventUrl.isNotBlank() && chans.size < 45) {
                startBackgroundBackupEnrichment()
            }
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

        // OSD inferior con barra rápida interactiva (al pulsar OK)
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

        overlayRadio = text(14.5f, Ui.MUTED)
        radioBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressDrawable = GradientDrawable().apply {
                setColor(Ui.ACCENT)
                cornerRadius = dp(4).toFloat()
            }
        }

        // Fila de controles rápidos enfocables con el D-Pad
        quickBar = hbox().apply { setPadding(0, dp(10), 0, dp(2)) }
        btnChannels = button("📺 Canales", compact = true) { showChannelsQuickDialog() }
        btnAudioTrack = button("🗣 Pista TV", compact = true) { showAudioTrackDialog() }
        btnAudioMix = button("🔊 Audio", compact = true) { cycleAudio(); updateQuickBarLabels(); resetOverlayTimer(true) }
        btnCompressor = button("🎚 Voz: OFF", compact = true) {
            applyAudioCompressor(prefs.audioCompressor.next())
            updateQuickBarLabels()
            resetOverlayTimer(true)
        }
        btnSync = button("🎯 Sincronizar", compact = true) { syncTapInternal(); updateQuickBarLabels(); resetOverlayTimer(true) }
        btnStation = button("📻 Emisora", compact = true) { showRadioStationDialog() }
        btnMore = button("⚙ Red / Más", compact = true) { closeQuickBar(); toggleDrawer() }

        listOf(btnChannels, btnAudioTrack, btnAudioMix, btnCompressor, btnSync, btnStation, btnMore).forEach { b ->
            quickBar.addView(b.margins(r = dp(8)))
        }
        quickBarScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(quickBar)
        }

        overlayKeys = text(12.5f, Ui.MUTED).apply { setPadding(0, dp(8), 0, 0) }

        overlayBox.addView(overlayNote)
        overlayBox.addView(overlayTitle)
        overlayBox.addView(chanRow)
        overlayBox.addView(overlayRadio)
        overlayBox.addView(radioBar, lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(5)).apply { setMargins(0, dp(5), 0, 0) })
        overlayBox.addView(quickBarScroll, lp())
        overlayBox.addView(overlayKeys)

        root.addView(
            overlayBox,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(dp(40), 0, dp(40), dp(26))
            },
        )

        // Cajón lateral de controles completos
        drawerContent = vbox().apply { setPadding(dp(20), dp(22), dp(20), dp(28)) }
        drawerScroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.drawer_bg)
            visibility = View.GONE
            addView(drawerContent)
        }
        root.addView(drawerScroll, FrameLayout.LayoutParams(dp(420), -1, Gravity.END))

        setContentView(root)
    }

    // ---------- Motor de vídeo y detección multiaudio ----------

    private val loadTimeout = Runnable { fail("el canal no responde") }

    private val statsTicker = object : Runnable {
        override fun run() {
            if (released || finishingFast) return
            if (prefs.showStats) {
                statsView.visibility = View.VISIBLE
                statsView.text = formatStatsText()
            } else {
                statsView.visibility = View.GONE
            }
            if (overlayBox.visibility == View.VISIBLE && prefs.audioMixMode != AudioMixMode.TV_ONLY) {
                refreshRadioBar()
            }
            video?.let { v ->
                val rendered = v.videoDecoderCounters?.renderedOutputBufferCount?.toLong() ?: -1L
                val frozenReason = watchdog.check(
                    nowWallMs = SystemClock.elapsedRealtime(),
                    isReady = v.playbackState == Player.STATE_READY,
                    isBuffering = v.playbackState == Player.STATE_BUFFERING,
                    playWhenReady = v.playWhenReady,
                    positionMs = v.currentPosition,
                    renderedFrames = rendered,
                )
                if (frozenReason != null) {
                    val bufSec = ((v.bufferedPosition - v.currentPosition).coerceAtLeast(0L) / 1000f)
                    if (frozenReason.contains("congelada") && bufSec >= 4.0f && !forceSoftwareVideo) {
                        // Buffer lleno pero el decodificador hardware (ej. Fire TV 4K 1ª gen AFTMM) se quedó atascado:
                        // reintenta automáticamente con decodificador software sin cortar la radio.
                        forceSoftwareVideo = true
                        showOverlay("Decodificador congelado (buffer ${fmtSec(bufSec)} s) · pasando a modo software…", long = true)
                        startVideo()
                    } else {
                        fail(frozenReason)
                    }
                }
            }
            ui.postDelayed(this, 1000)
        }
    }

    private fun startVideo() {
        watchdog.reset()
        sameUrlRecoveries = 0
        video?.release()
        audioTracks = emptyList()
        val player = VideoConfig.buildExoPlayer(
            this,
            prefs.bufferProfile,
            streamUserAgent,
            preferSoftwareVideo = forceSoftwareVideo,
            audioCompressor = tvCompressor,
        )
        video = player
        playerView.player = player
        player.volume = tvVolumeForCurrentMix()
        // En modo Solo radio desactivamos la pista de audio TV para no abrir un segundo AudioTrack
        // (evita bloqueos por Bluetooth A2DP en Fire TV Stick 4K 1ª gen / Fire OS 6).
        if (prefs.audioMixMode == AudioMixMode.RADIO_ONLY) {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
        }

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (finishingFast) return
                when (state) {
                    Player.STATE_READY -> {
                        ui.removeCallbacks(loadTimeout)
                        center.visibility = View.GONE
                        attempts = 0
                        val okUrl = candidates.getOrNull(current).orEmpty()
                        val ext = VideoConfig.detectExt(okUrl)
                        if (ext.isNotBlank()) prefs.preferredStreamExt = ext
                        val curSite = sites.getOrNull(chIdx)?.takeIf { it.isNotBlank() }
                        val curChan = chans.getOrNull(chIdx)
                        if (curSite != null && curChan != null) {
                            scope.launch(Dispatchers.IO) { runCatching { prefs.rememberIfEmpty(curSite, curChan) } }
                        }

                        if (stallStartWallMs > 0L) {
                            val stalled = (SystemClock.elapsedRealtime() - stallStartWallMs) / 1000f
                            stallStartWallMs = 0L
                            if (stalled >= 0.6f && prefs.autoAdjust && prefs.audioMixMode != AudioMixMode.TV_ONLY) {
                                changeDelay(stalled, "Corte de ${fmtSec(stalled)} s: radio reajustada")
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
                val foundAudio = ArrayList<PlayerStateBus.AudioTrackInfo>()
                var audioNumber = 0
                for ((gIdx, g) in tracks.groups.withIndex()) {
                    if (g.type == C.TRACK_TYPE_AUDIO) {
                        for (tIdx in 0 until g.length) {
                            if (!g.isTrackSupported(tIdx)) continue
                            audioNumber++
                            val f = g.getTrackFormat(tIdx)
                            val sel = g.isTrackSelected(tIdx)
                            foundAudio += PlayerStateBus.AudioTrackInfo(
                                id = "$gIdx:$tIdx",
                                label = formatAudioTrackLabel(audioNumber, f),
                                selected = sel,
                            )
                            if (sel) audCodec = (f.sampleMimeType ?: "").removePrefix("audio/")
                        }
                    } else if (g.type == C.TRACK_TYPE_VIDEO && g.isSelected) {
                        for (i in 0 until g.length) {
                            if (!g.isTrackSelected(i)) continue
                            val f = g.getTrackFormat(i)
                            if (f.frameRate != Format.NO_VALUE.toFloat() && f.frameRate > 1f) {
                                vidFps = f.frameRate
                                if (prefs.autoFrameRate && VideoConfig.applyAutoFrameRate(this@PlayerActivity, vidFps) != null) {
                                    afrApplied = true
                                }
                            }
                            vidCodec = (f.sampleMimeType ?: "").removePrefix("video/")
                            if (f.bitrate > 0) vidBitrateKbps = f.bitrate / 1000
                        }
                    }
                }
                audioTracks = foundAudio
                if (quickBarActive) updateQuickBarLabels()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (finishingFast) return
                val code = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                fail(if (code != null) "HTTP $code" else error.errorCodeName.removePrefix("ERROR_CODE_").lowercase())
            }
        })

        ui.removeCallbacks(statsTicker)
        ui.post(statsTicker)
        load()
    }

    private fun formatAudioTrackLabel(index: Int, f: Format): String {
        val lang = when (f.language?.lowercase()?.take(3)) {
            "es", "spa" -> "Español"
            "en", "eng" -> "Inglés"
            "ca", "cat" -> "Catalán"
            "eu", "eus", "baq" -> "Euskera"
            "gl", "glg" -> "Gallego"
            "fr", "fra", "fre" -> "Francés"
            "it", "ita" -> "Italiano"
            "de", "deu", "ger" -> "Alemán"
            "pt", "por" -> "Portugués"
            "qaa", "mul" -> "Ambiente / V.O."
            "und", null, "" -> "Pista $index"
            else -> Locale(f.language!!).getDisplayLanguage(Locale("es")).replaceFirstChar { it.uppercase() }
        }
        val custom = f.label?.trim()?.takeIf { it.isNotBlank() && !it.equals(lang, true) }
        val codec = (f.sampleMimeType ?: "").removePrefix("audio/").uppercase()
            .replace("MP4A-LATM", "AAC").replace("MPEG-L2", "MP2").replace("EAC3", "E-AC3")
        val ch = when (f.channelCount) {
            1 -> "Mono"
            2 -> "2.0"
            6 -> "5.1"
            8 -> "7.1"
            else -> if (f.channelCount > 0) "${f.channelCount}ch" else ""
        }
        val tech = listOf(codec, ch).filter { it.isNotBlank() }.joinToString(" ")
        val main = if (custom != null) "$lang · $custom" else if (lang.startsWith("Pista")) lang else "Pista $index · $lang"
        return if (tech.isNotBlank()) "$main ($tech)" else main
    }

    private fun applyAudioTrackSelection(trackId: String) {
        val p = video ?: return
        val parts = trackId.split(':')
        if (parts.size != 2) return
        val gIdx = parts[0].toIntOrNull() ?: return
        val tIdx = parts[1].toIntOrNull() ?: return
        val groups = p.currentTracks.groups
        if (gIdx !in groups.indices) return
        val grp = groups[gIdx]
        if (grp.type != C.TRACK_TYPE_AUDIO || tIdx !in 0 until grp.length) return

        p.trackSelectionParameters = p.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(TrackSelectionOverride(grp.mediaTrackGroup, listOf(tIdx)))
            .build()

        // Si estaba en Solo radio (tele muteada), pasamos a Solo tele o Radio + estadio para oír el cambio
        val lbl = audioTracks.firstOrNull { it.id == trackId }?.label ?: "Pista seleccionada"
        if (prefs.audioMixMode == AudioMixMode.RADIO_ONLY) {
            prefs.audioMixMode = AudioMixMode.TV_ONLY
            applyAudioMix()
            showOverlay("Audio TV: $lbl (cambiado a Solo tele)", long = true)
        } else {
            showOverlay("Audio TV: $lbl", long = false)
        }
    }

    private fun load() {
        val p = video ?: return
        val url = candidates.getOrNull(current) ?: return
        watchdog.reset()
        center.visibility = View.VISIBLE
        center.text = if (attempts == 0 && current == 0) "Cargando ${chans.getOrNull(chIdx)?.name ?: "canal"}…"
        else "Probando alternativa (${current + 1}/${candidates.size})…"
        val b = MediaItem.Builder().setUri(url)
        if (url.contains(".m3u8", true)) b.setMimeType(MimeTypes.APPLICATION_M3U8)
        p.setMediaItem(b.build())
        p.prepare()
        p.playWhenReady = true
        ui.removeCallbacks(loadTimeout)
        ui.postDelayed(loadTimeout, if (wasReady) 16_000L else 9_000L)
    }

    private fun fail(reason: String) {
        if (released || finishingFast) return
        ui.removeCallbacks(loadTimeout)
        watchdog.reset()
        val p = video ?: return
        p.stop()
        if (wasReady && sameUrlRecoveries < 2) {
            sameUrlRecoveries++
            if (stallStartWallMs == 0L) stallStartWallMs = SystemClock.elapsedRealtime()
            wasReady = false
            center.visibility = View.VISIBLE
            center.text = "Corte de señal ($reason). Reconectando (${sameUrlRecoveries}/2)…"
            ui.postDelayed({ if (!released && !finishingFast) load() }, 1600)
            return
        }
        wasReady = false
        sameUrlRecoveries = 0
        errors += "${shortUrl(candidates[current])}: $reason"
        attempts++
        current = (current + 1) % candidates.size
        if (attempts >= candidates.size && chIdx + 1 < chans.size) {
            val bad = chans[chIdx].name
            chIdx++
            candidates = VideoConfig.variantsOf(chans[chIdx].url, prefs.preferredStreamExt)
            current = 0; attempts = 0; sameUrlRecoveries = 0; stallStartWallMs = 0L
            showOverlay("«$bad» no responde. Saltando a «${chans[chIdx].name}»", long = true)
            ui.postDelayed({ if (!released && !finishingFast) load() }, 600)
            return
        }
        if (attempts >= candidates.size) {
            center.visibility = View.VISIBLE
            center.text = "No se puede abrir este canal.\n\n" + errors.takeLast(3).joinToString("\n") +
                "\n\nPulsa OK o MENU para cambiar de canal o rotar Gluetun / VPN."
            return
        }
        ui.postDelayed({ if (!released && !finishingFast) load() }, 500)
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
        val disableTvAudio = mode == AudioMixMode.RADIO_ONLY
        video?.let { v ->
            v.volume = tvVolumeForCurrentMix()
            val curDisabled = v.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO)
            if (curDisabled != disableTvAudio) {
                v.trackSelectionParameters = v.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, disableTvAudio)
                    .build()
            }
        }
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
        showOverlay(note, interactive = quickBarActive)
    }

    private fun cycleAudio() {
        prefs.audioMixMode = prefs.audioMixMode.next()
        applyAudioMix()
        showOverlay("Audio: ${prefs.audioMixMode.label}", interactive = quickBarActive)
    }

    private fun syncTapInternal() {
        if (prefs.audioMixMode == AudioMixMode.TV_ONLY) {
            showOverlay("Activa la radio primero (▶❚❚)", interactive = quickBarActive)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (syncStart == 0L || now - syncStart > 90_000) {
            syncStart = now
            showOverlay("Sincronizando: pulsa «Sincronizar» (u OK) otra vez cuando lo VEAS en la tele", long = true, interactive = quickBarActive)
        } else {
            val d = (now - syncStart) / 1000f
            syncStart = 0
            changeDelay(d, "Radio retrasada ${fmtSec(d)} s más")
        }
    }

    private fun switchToChannel(idx: Int) {
        if (chans.isEmpty() || released || finishingFast) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastChannelSwitchMs < 220L) return
        lastChannelSwitchMs = now
        val target = ((idx % chans.size) + chans.size) % chans.size
        ui.removeCallbacks(loadTimeout)
        watchdog.reset()
        chIdx = target
        candidates = VideoConfig.variantsOf(chans[chIdx].url, prefs.preferredStreamExt)
        current = 0; attempts = 0; sameUrlRecoveries = 0; wasReady = false; stallStartWallMs = 0L
        audioTracks = emptyList()
        errors.clear()
        video?.stop()
        load()
        showOverlay(interactive = false)
    }

    /**
     * En segundo plano (una vez arrancado el vídeo principal), consulta la ficha mundial del evento
     * en Live Guide y añade hasta 50 streams internacionales de respaldo sin ralentizar la apertura.
     */
    private fun startBackgroundBackupEnrichment() {
        val url = eventUrl
        if (url.isBlank()) return
        scope.launch {
            delay(1_400L)
            if (released || finishingFast || isFinishing || isDestroyed) return@launch
            try {
                val baseMatch = Match(
                    date = "",
                    time = "",
                    competition = "",
                    home = title,
                    away = "",
                    channels = eventChannels,
                    channelIds = eventChannelIds,
                    eventUrl = url,
                )
                val fetched = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(5_000L) { LiveGuide.fetchEventStations(url) }.orEmpty()
                }
                if (released || finishingFast || fetched.isEmpty()) return@launch
                val countries = withContext(Dispatchers.IO) { Stations.countryIndex(filesDir) }
                val idIndex = withContext(Dispatchers.IO) { Stations.idIndex(filesDir) }
                val merged = LiveGuide.mergeEventStations(baseMatch, fetched, idIndex, countries)
                val existingUrls = chans.mapTo(HashSet()) { it.url }

                data class Extra(val ch: Channel, val site: String, val siteName: String, val prio: Int, val q: Double)
                val extras = withContext(Dispatchers.Default) {
                    val found = ArrayList<Extra>()
                    val seen = HashSet<String>(existingUrls)
                    val userCountries = prefs.countries.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
                    val unmapped = ArrayList<Triple<Int, String, Int>>()

                    // 1) Canales asignados en países adicionales del evento
                    for ((i, name) in merged.channels.withIndex()) {
                        if (released || finishingFast) break
                        val ref = merged.refs[i]
                        val country = countries[ref] ?: Countries.ofStationName(name)
                        val mapped = prefs.mappings(ref)
                        if (mapped.isNotEmpty()) {
                            for (ch in mapped) {
                                if (seen.add(ch.url)) {
                                    val es = country == "16" || Countries.channelIs(ch.name, ch.group, "16") == true
                                    found += Extra(ch, ref, name, if (es) 5 else 4, Names.quality(ch.name, ch.group))
                                }
                            }
                        } else {
                            val prio = when {
                                country == "16" -> 3
                                country != null && country in userCountries -> 2
                                country in BACKUP_COUNTRIES -> 1
                                else -> 0
                            }
                            unmapped += Triple(i, name, prio)
                        }
                    }

                    // 2) Respaldos automáticos claros del catálogo IPTV (solo si la lista ya está cargada)
                    val remainingCap = (50 - existingUrls.size - found.size).coerceAtLeast(0)
                    if (remainingCap > 0 && unmapped.isNotEmpty() && !app.playlist.isEmpty()) {
                        val idx = app.playlist.index()
                        val tagRx = Regex("""\s*\[[^\]]+\]\s*$""")
                        var addedTotal = 0
                        for ((i, name, prio) in unmapped.sortedByDescending { it.third }.take(24)) {
                            if (released || finishingFast || addedTotal >= remainingCap) break
                            yield()
                            val ref = merged.refs[i]
                            val country = countries[ref] ?: Countries.ofStationName(name)
                            val query = name.replace(tagRx, "").trim()
                            val clear = AutoAssign.clearMatches(idx, query, country)
                            var perSt = 0
                            val limit = if (prio >= 2) 4 else 3
                            for (ch in clear) {
                                if (seen.add(ch.url)) {
                                    found += Extra(ch, ref, name, prio, Names.quality(ch.name, ch.group))
                                    addedTotal++
                                    if (++perSt >= limit || addedTotal >= remainingCap) break
                                }
                            }
                        }
                    }

                    found.sortedWith(compareByDescending<Extra> { it.prio }.thenByDescending { it.q })
                }

                if (released || finishingFast || isFinishing || isDestroyed) return@launch
                if (extras.isNotEmpty()) {
                    val curUrls = chans.mapTo(HashSet()) { it.url }
                    val toAdd = extras.filter { curUrls.add(it.ch.url) }
                    if (toAdd.isNotEmpty()) {
                        chans = chans + toAdd.map { it.ch }
                        sites = sites + toAdd.map { it.site }
                        siteNames = siteNames + toAdd.map { it.siteName }
                        if (quickBarActive) updateQuickBarLabels()
                        if (isDrawerOpen()) rebuildDrawer()
                    }
                }
            } finally {
                // Libera el índice de 54k canales de RAM una vez obtenidos los respaldos del partido
                app.playlist.trimMemory()
            }
        }
    }

    // ---------- Diálogos rápidos de la barra inferior ----------

    private fun showChannelsQuickDialog() {
        closeQuickBar()
        if (chans.size <= 1) {
            showOverlay("Este evento solo tiene un canal asignado")
            return
        }
        val opts = chans.mapIndexed { idx, ch ->
            val site = siteNames.getOrNull(idx)?.takeIf { it.isNotBlank() }
            val sub = listOfNotNull(site, ch.group.takeIf { it.isNotBlank() }).joinToString(" · ")
            TvDialogs.Option(
                title = (if (idx == chIdx) "▶ " else "") + ch.name,
                subtitle = sub.takeIf { it.isNotBlank() },
                badge = ch.qualityBadge(),
                badgeColor = if (idx == chIdx) Ui.ACCENT else Ui.OK,
                selected = idx == chIdx,
            ) { switchToChannel(idx) }
        }
        TvDialogs.showList(this, "Canales del evento (${chans.size})", options = opts)
    }

    private fun showAudioTrackDialog() {
        closeQuickBar()
        if (audioTracks.isEmpty()) {
            showOverlay("Este canal solo ofrece 1 pista de audio (o aún está cargando)")
            return
        }
        val opts = audioTracks.map { tr ->
            TvDialogs.Option(
                title = (if (tr.selected) "✓ " else "") + tr.label,
                badge = if (tr.selected) "Activa" else null,
                selected = tr.selected,
            ) { applyAudioTrackSelection(tr.id) }
        }
        TvDialogs.showList(this, "Pista de audio de la emisión (${audioTracks.size})", options = opts)
    }

    private fun showRadioStationDialog() {
        closeQuickBar()
        val opts = RadioPreset.BUILTIN.map { pr ->
            val sel = prefs.radioUrl == pr.url
            TvDialogs.Option(
                title = (if (sel) "✓ " else "") + pr.name,
                badge = if (sel) "Activa" else null,
                selected = sel,
            ) { switchRadio(pr.name, pr.url) }
        }
        TvDialogs.showList(this, "Emisora de radio", options = opts)
    }

    // ---------- Cajón lateral de controles ----------

    private fun isDrawerOpen() = drawerScroll.visibility == View.VISIBLE

    private fun closeQuickBar() {
        quickBarActive = false
        quickBarScroll.visibility = View.GONE
    }

    private fun toggleDrawer() {
        if (isDrawerOpen()) {
            drawerScroll.visibility = View.GONE
            showOverlay(interactive = false)
        } else {
            closeQuickBar()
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

        if (audioTracks.isNotEmpty()) {
            section("Pista de audio de la emisión (${audioTracks.size})")
            audioTracks.forEach { tr ->
                val mark = if (tr.selected) "✓ " else "   "
                item("$mark${tr.label}") {
                    drawerScroll.visibility = View.GONE
                    applyAudioTrackSelection(tr.id)
                }
            }
        }

        section("Modo de sonido")
        for (m in AudioMixMode.values()) {
            val mark = if (prefs.audioMixMode == m) "✓ " else "   "
            item("$mark${m.label}") {
                prefs.audioMixMode = m
                applyAudioMix()
                rebuildDrawer()
            }
        }

        section("Nivelador de voz (evita picos y gritos)")
        for (cm in AudioCompressorMode.values()) {
            val mark = if (prefs.audioCompressor == cm) "✓ " else "   "
            item("$mark${cm.label}") {
                applyAudioCompressor(cm)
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
        item((if (forceSoftwareVideo) "✓ " else "   ") + "Decodificador vídeo: " + if (forceSoftwareVideo) "Software (compat.)" else "Hardware (auto)") {
            forceSoftwareVideo = !forceSoftwareVideo
            prefs.softwareVideoDecoder = forceSoftwareVideo
            drawerScroll.visibility = View.GONE
            showOverlay(
                "Decodificador vídeo: " + if (forceSoftwareVideo) "Software (compatibilidad)" else "Hardware (auto)",
                long = true,
            )
            startVideo()
        }

        if (prefs.proxy.isNotBlank()) {
            section("Raspberry Pi · Gluetun (recomendado)")
            if (!Net.viaRaspberry) {
                item("🌐 Usar Raspberry (Gluetun)") {
                    drawerScroll.visibility = View.GONE
                    switchToGluetunLive()
                }
            }
            item("🌍 Cambiar país en Gluetun…") {
                drawerScroll.visibility = View.GONE
                openGluetunCountryPickerLive()
            }
            item("🔄 Rotar túnel Gluetun") {
                drawerScroll.visibility = View.GONE
                rotateGluetunLive()
            }
        }

        section("VPN WireGuard en Fire TV (viajes)")
        item("🔒 Elegir país Proton en Fire TV…") {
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

    private fun openGluetunCountryPickerLive() {
        val opts = ProtonCatalog.GLUETUN_COUNTRIES.map { (en, es) ->
            val current = Net.lastExitCountry.contains(en, true)
            TvDialogs.Option(
                title = (if (current) "✓ " else "") + es,
                subtitle = en,
                badge = if (current) "Actual" else null,
                selected = current,
            ) { switchGluetunCountryLive(en, es) }
        }
        TvDialogs.showList(
            this,
            "Gluetun · Cambiar país (Raspberry Pi)",
            subtitle = "Mantiene WireGuard a velocidad de kernel en tu Raspberry",
            options = opts,
            negativeLabel = "Cancelar",
        )
    }

    private fun switchGluetunCountryLive(countryEn: String, countryEs: String) {
        showOverlay("Cambiando país en Gluetun a $countryEs…", long = true)
        scope.launch {
            val st = withContext(Dispatchers.IO) {
                val r = GluetunClient.switchCountry(prefs.proxy, prefs.gluetunControl, prefs.gluetunApiKey, countryEn)
                if (r.controlReachable && r.vpnRunning) {
                    Net.updateExitInfo(r)
                    if (prefs.networkMode == NetworkMode.WIREGUARD) prefs.networkMode = NetworkMode.GLUETUN
                    Net.prepare(app, forceCheck = true)
                }
                r
            }
            if (released || finishingFast) return@launch
            if (st.controlReachable && st.vpnRunning) {
                showOverlay("Gluetun conectado: ${st.summary()}", long = true)
                reloadVideoForNewNetwork()
            } else {
                showOverlay(st.error ?: "No se pudo cambiar de país en Gluetun", long = true)
            }
        }
    }

    private fun switchToGluetunLive() {
        showOverlay("Cambiando a Raspberry (Gluetun)…", long = true)
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                prefs.networkMode = NetworkMode.GLUETUN
                Net.prepare(app, forceCheck = true)
            }
            if (released || finishingFast) return@launch
            showOverlay(err ?: "Conectado por ${Net.activeRouteLabel(app)}", long = true)
            reloadVideoForNewNetwork()
        }
    }

    private fun openProtonPickerLive() {
        if (prefs.protonBaseConf() == null) {
            showOverlay("Sube un fichero .conf de Proton en Ajustes para usar el selector local", long = true)
            return
        }
        showOverlay("Cargando países de Proton VPN…", long = true)
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { ProtonCatalog.load(filesDir) } }
            if (released || finishingFast) return@launch
            res.onFailure { showOverlay("Error catálogo Proton: ${it.message}", long = true) }
                .onSuccess { servers ->
                    val countries = ProtonCatalog.countries(servers)
                    val opts = countries.map { c ->
                        TvDialogs.Option(
                            title = c.labelEs,
                            subtitle = "${c.count} servidores",
                        ) { connectFastestInCountryLive(servers, c) }
                    }
                    TvDialogs.showList(
                        this@PlayerActivity,
                        "Proton WireGuard en Fire TV · Elige país",
                        options = opts,
                        negativeLabel = "Cancelar",
                    )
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
            if (released || finishingFast) return@launch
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
            if (released || finishingFast) return@launch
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
                Net.updateExitInfo(r)
                Net.prepare(app, forceCheck = true)
                r
            }
            if (released || finishingFast) return@launch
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
            if (released || finishingFast) return@launch
            if (err == null) {
                showOverlay("Conectado a ${profile.name}", long = true)
                reloadVideoForNewNetwork()
            } else {
                showOverlay("Error VPN: $err", long = true)
            }
        }
    }

    // ---------- Salida instantánea al pulsar Atrás ----------

    private fun finishFast() {
        if (finishingFast) return
        finishingFast = true
        PlayerStateBus.lastExitRealtimeMs = SystemClock.elapsedRealtime()
        if (PlayerStateBus.controller === this) PlayerStateBus.controller = null
        ui.removeCallbacksAndMessages(null)
        scope.cancel()
        // Silencia y detiene al instante sin bloquear el hilo principal esperando al socket HTTP del proxy
        app.radio.setVolume(0f)
        video?.volume = 0f
        video?.playWhenReady = false
        playerView.player = null
        thread(name = "iptv-cancel-exit") {
            runCatching { Net.iptvStreamClient().dispatcher.cancelAll() }
        }
        if (afrApplied) {
            VideoConfig.resetFrameRate(this)
            afrApplied = false
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    /** ⏪ / ⏩: 1 toque = ±0,5 s; 2 toques rápidos (<420 ms) = ±5,0 s exactos. */
    private fun handleRadioSeekKey(keyCode: Int, repeatCount: Int) {
        if (prefs.audioMixMode == AudioMixMode.TV_ONLY) {
            showOverlay("Sonido de la tele activo · pulsa ▶❚❚ para activar la radio", interactive = quickBarActive)
            return
        }
        val sign = if (keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) 1f else -1f
        if (repeatCount > 0) {
            lastSeekKeyCode = 0
            changeDelay(sign * 0.5f)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lastSeekKeyCode == keyCode && now - lastSeekTapMs <= 420L) {
            // Ya sumamos 0,5 s en el 1er toque: sumamos 4,5 s más para un salto exacto de ±5,0 s
            lastSeekKeyCode = 0
            lastSeekTapMs = 0L
            changeDelay(sign * 4.5f, "Retardo radio ${if (sign > 0) "+5,0" else "-5,0"} s (doble toque)")
        } else {
            lastSeekKeyCode = keyCode
            lastSeekTapMs = now
            changeDelay(sign * 0.5f)
        }
    }

    // ---------- Mando Fire TV ----------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (finishingFast) return true
        val down = event.action == KeyEvent.ACTION_DOWN

        // 1. Botón ATRÁS: cierra cajón → cierra barra rápida → sale al instante
        if (down && event.keyCode == KeyEvent.KEYCODE_BACK) {
            when {
                isDrawerOpen() -> toggleDrawer()
                quickBarActive -> {
                    closeQuickBar()
                    overlayBox.visibility = View.GONE
                }
                else -> finishFast()
            }
            return true
        }

        // 2. Con el cajón lateral abierto: navegación normal del D-Pad (← en el cajón también puede cerrarlo si lo deseas vía Atrás/Menu)
        if (isDrawerOpen()) {
            if (down && (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT)) {
                toggleDrawer()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // 3. Con la barra rápida abierta (tras pulsar OK):
        //    ←/→ navegan entre los 6 botones; ⏪/⏩ ajustan radio (1 toque ±0,5 s / 2 toques ±5 s); ↑ sube canal / ↓ baja canal
        if (quickBarActive) {
            if (!down) return super.dispatchKeyEvent(event)
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (event.repeatCount == 0 && chans.size >= 2) switchToChannel(chIdx + 1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (event.repeatCount == 0 && chans.size >= 2) switchToChannel(chIdx - 1)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    handleRadioSeekKey(event.keyCode, event.repeatCount)
                    resetOverlayTimer(true)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (event.repeatCount == 0) { cycleAudio(); updateQuickBarLabels(); resetOverlayTimer(true) }
                    return true
                }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                    if (event.repeatCount == 0) toggleDrawer()
                    return true
                }
                else -> {
                    resetOverlayTimer(true)
                    return super.dispatchKeyEvent(event)
                }
            }
        }

        // 4. Viendo el vídeo limpio (sin barras abiertas):
        //    ↑ sube canal / ↓ baja canal · ⏪/⏩: radio ±0,5 s (×2: ±5 s) · ←: pista multiaudio TV · →: cajón lateral · OK: barra rápida
        if (!down) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> if (event.repeatCount == 0) {
                if (chans.size < 2) showOverlay("Este evento solo tiene un canal") else switchToChannel(chIdx + 1)
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> if (event.repeatCount == 0) {
                if (chans.size < 2) showOverlay("Este evento solo tiene un canal") else switchToChannel(chIdx - 1)
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (event.repeatCount == 0) showAudioTrackDialog()
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (event.repeatCount == 0) toggleDrawer()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND ->
                handleRadioSeekKey(event.keyCode, event.repeatCount)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.repeatCount == 0) {
                    if (syncStart != 0L) syncTapInternal()
                    else showOverlay(interactive = true)
                } else if (event.repeatCount == 5) {
                    toggleDrawer()
                }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE ->
                if (event.repeatCount == 0) cycleAudio()
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> if (event.repeatCount == 0) toggleDrawer()
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    // ---------- OSD y barra rápida ----------

    private val hideOverlay = Runnable {
        closeQuickBar()
        overlayBox.visibility = View.GONE
    }

    private fun resetOverlayTimer(long: Boolean) {
        ui.removeCallbacks(hideOverlay)
        ui.postDelayed(hideOverlay, if (long) 9000L else 4200L)
    }

    private fun updateQuickBarLabels() {
        btnChannels.text = "📺 Canales (${chIdx + 1}/${chans.size})"
        val selIdx = audioTracks.indexOfFirst { it.selected }
        btnAudioTrack.text = if (audioTracks.size > 1) {
            "🗣 Pista TV (${if (selIdx >= 0) selIdx + 1 else 1}/${audioTracks.size})"
        } else {
            "🗣 Pista TV"
        }
        btnAudioMix.text = "🔊 ${prefs.audioMixMode.label}"
        btnCompressor.text = "🎚 Voz: ${prefs.audioCompressor.shortLabel}"
        btnSync.text = if (syncStart != 0L) "🎯 ¡AHORA! (2º toque)" else "🎯 Sincronizar"
    }

    private fun refreshRadioBar() {
        val saved = app.radio.historySeconds()
        val delay = prefs.delay
        val pct = if (delay <= 0.1f) 100 else ((saved / delay) * 100f).toInt().coerceIn(0, 100)
        radioBar.progress = pct
    }

    private fun showOverlay(note: String? = null, long: Boolean = false, interactive: Boolean = false) {
        if (isDrawerOpen() || finishingFast) return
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
            val trLbl = audioTracks.firstOrNull { it.selected }?.label?.let { " · $it" } ?: ""
            overlayRadio.text = "📺 Sonido de la tele$trLbl  ·  ${Net.activeRouteLabel(app)}"
            radioBar.visibility = View.GONE
        }

        if (interactive) {
            val wasActive = quickBarActive
            quickBarActive = true
            quickBarScroll.visibility = View.VISIBLE
            updateQuickBarLabels()
            overlayKeys.text = "←/→ elegir botón   OK pulsar   ↑/↓ canal   ⏪/⏩ ±0,5 s (×2: ±5 s)   Atrás ocultar"
            if (!wasActive) {
                quickBar.post { btnChannels.requestFocus() }
            }
        } else {
            closeQuickBar()
            overlayKeys.text = "↑/↓ canal   ⏪/⏩ ±0,5 s (×2: ±5 s)   ← pistas audio   → menú/canales   OK barra   ▶❚❚ audio"
        }

        overlayBox.visibility = View.VISIBLE
        resetOverlayTimer(long || interactive)
    }

    private fun formatStatsText(): String {
        val bufSec = video?.let { ((it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) / 1000f) } ?: 0f
        val frames = video?.videoDecoderCounters?.renderedOutputBufferCount ?: 0
        val decTag = if (forceSoftwareVideo) "SW" else "HW"
        val hz = VideoConfig.currentRefreshRate(this)
        val res = if (vidW > 0) "${vidW}×${vidH}" else "—"
        val fps = if (vidFps > 0f) String.format("%.1f fps", vidFps) else "—"
        val hzStr = if (hz > 0f) String.format("%.0f Hz", hz) else "—"
        val br = if (vidBitrateKbps > 0) "${vidBitrateKbps} kbps" else "—"
        val compTag = if (prefs.audioCompressor != AudioCompressorMode.OFF) " · Nivelador: ${prefs.audioCompressor.shortLabel}" else ""
        return buildString {
            appendLine("$res · $fps → $hzStr  (AFR ${if (prefs.autoFrameRate) "ON" else "OFF"})$compTag")
            appendLine("Códecs: ${vidCodec.ifBlank { "—" }} [$decTag] / ${audCodec.ifBlank { "—" }} (${audioTracks.size} pistas) · $br")
            appendLine("Buffer: ${fmtSec(bufSec)} s (${prefs.bufferProfile.id}) · Frames: $frames · Radio: ${fmtSec(app.radio.historySeconds())} s")
            append("Red: ${Net.activeRouteLabel(app)}")
        }
    }

    private fun applyAudioCompressor(mode: AudioCompressorMode) {
        prefs.audioCompressor = mode
        tvCompressor.mode = mode
        app.radio.setCompressor(mode)
        app.scheduleSyncPush()
        showOverlay("Nivelador de voz: ${mode.label}", long = false, interactive = quickBarActive)
    }

    // ---------- Implementación de PlayerStateBus.Controller ----------

    override fun currentSnapshot(): PlayerStateBus.Snapshot {
        val bufSec = video?.let { ((it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) / 1000f) } ?: 0f
        return PlayerStateBus.Snapshot(
            playing = !released && !finishingFast,
            title = title,
            channels = chans,
            channelIndex = chIdx,
            audioTracks = audioTracks,
            radioName = prefs.radioName,
            radioUrl = prefs.radioUrl,
            radioStatus = app.radio.status,
            delaySec = prefs.delay,
            historySec = app.radio.historySeconds(),
            audioMix = prefs.audioMixMode,
            audioCompressor = prefs.audioCompressor,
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

    private inline fun runIfAlive(crossinline block: () -> Unit) {
        runOnUiThread {
            if (!released && !finishingFast && !isFinishing && !isDestroyed) block()
        }
    }

    override fun adjustDelay(deltaSec: Float) = runIfAlive { changeDelay(deltaSec) }
    override fun setDelayExact(sec: Float) = runIfAlive { setDelayInternal(sec, "Retardo: ${fmtSec(sec)} s") }
    override fun syncTap() = runIfAlive { syncTapInternal() }
    override fun setAudioMix(mode: AudioMixMode) = runIfAlive {
        prefs.audioMixMode = mode
        applyAudioMix()
        showOverlay("Audio: ${mode.label}")
    }
    override fun setAudioCompressor(mode: AudioCompressorMode) = runIfAlive {
        applyAudioCompressor(mode)
        if (quickBarActive) updateQuickBarLabels()
    }
    override fun selectChannel(index: Int) = runIfAlive { switchToChannel(index) }
    override fun selectAudioTrack(trackId: String) = runIfAlive { applyAudioTrackSelection(trackId) }
    override fun switchRadio(name: String, url: String) = runIfAlive {
        prefs.radioName = name
        prefs.radioUrl = url
        if (prefs.audioMixMode == AudioMixMode.TV_ONLY) prefs.audioMixMode = AudioMixMode.RADIO_ONLY
        app.radio.setDelay(prefs.delay)
        app.radio.switchStation(url, Http.UA)
        applyAudioMix()
        showOverlay("Emisora: $name", long = true)
    }
    override fun setBufferProfile(profile: BufferProfile) = runIfAlive {
        prefs.bufferProfile = profile
        showOverlay("Buffer cambiado a ${profile.label}. Recargando…", long = true)
        reloadVideoForNewNetwork()
    }
    override fun toggleAfr() = runIfAlive {
        prefs.autoFrameRate = !prefs.autoFrameRate
        if (prefs.autoFrameRate && vidFps > 1f) {
            if (VideoConfig.applyAutoFrameRate(this, vidFps) != null) afrApplied = true
        } else if (afrApplied) {
            VideoConfig.resetFrameRate(this)
            afrApplied = false
        }
        showOverlay("Auto Frame Rate: ${if (prefs.autoFrameRate) "activado" else "desactivado"}")
    }
    override fun toggleStats() = runIfAlive {
        prefs.showStats = !prefs.showStats
        statsView.visibility = if (prefs.showStats) View.VISIBLE else View.GONE
    }
    override fun reloadVideoForNewNetwork() = runIfAlive {
        wasReady = false
        attempts = 0
        current = 0
        startVideo()
    }

    // ---------- Ciclo de vida ----------

    override fun onStart() {
        super.onStart()
        if (pausedByLifecycle && !released && !finishingFast) {
            pausedByLifecycle = false
            watchdog.reset()
            video?.playWhenReady = true
            applyAudioMix()
        }
    }

    override fun onStop() {
        super.onStop()
        watchdog.reset()
        app.scheduleSyncPush()
        if (!isFinishing && !finishingFast) {
            pausedByLifecycle = true
            video?.playWhenReady = false
            app.radio.setVolume(0f)
        } else {
            // Ya estamos cerrando: paramos reproducción aquí y liberamos en onDestroy para no frenar la transición
            video?.stop()
        }
    }

    private fun releaseAll() {
        if (released) return
        released = true
        if (PlayerStateBus.controller === this) PlayerStateBus.controller = null
        ui.removeCallbacksAndMessages(null)
        scope.cancel()
        if (afrApplied) {
            VideoConfig.resetFrameRate(this)
            afrApplied = false
        }
        playerView.player = null
        video?.release()
        video = null
        app.radio.setVolume(0f)
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseAll()
    }

    companion object {
        private val BACKUP_COUNTRIES = setOf(
            "16", "19", "17", "4", "18", "2", "10", "33", "6", "5", "15",
            "30", "1", "7", "42", "25", "24", "34", "31", "21", "22", "35", "44", "3",
        )

        fun intent(ctx: Context, ch: Channel, title: String) =
            intent(ctx, listOf(ch), emptyList(), emptyList(), title, false)

        fun intent(
            ctx: Context,
            chans: List<Channel>,
            sites: List<String>,
            siteNames: List<String>,
            title: String,
            auto: Boolean,
            eventUrl: String = "",
            eventChannels: List<String> = emptyList(),
            eventChannelIds: List<String> = emptyList(),
        ): Intent = Intent(ctx, PlayerActivity::class.java)
            .putStringArrayListExtra("urls", ArrayList(chans.map { it.url }))
            .putStringArrayListExtra("names", ArrayList(chans.map { it.name }))
            .putStringArrayListExtra("groups", ArrayList(chans.map { it.group }))
            .putStringArrayListExtra("sites", ArrayList(sites))
            .putStringArrayListExtra("siteNames", ArrayList(siteNames))
            .putExtra("title", title)
            .putExtra("auto", auto)
            .putExtra("eventUrl", eventUrl)
            .putStringArrayListExtra("eventChannels", ArrayList(eventChannels))
            .putStringArrayListExtra("eventChannelIds", ArrayList(eventChannelIds))
    }
}
