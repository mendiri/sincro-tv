package es.sincro.tv.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import es.sincro.tv.AudioCompressorMode

/**
 * Reproductor de radio de fondo v2.0:
 * - Graba continuamente en buffer directo off-heap.
 * - Ante microcortes de red reconecta SIN perder el colchón de retardo acumulado.
 * - Soporta volumen continuo, nivelador/compresor de voz en caliente y cambio limpio de emisora.
 */
@OptIn(UnstableApi::class)
class RadioPlayer(private val ctx: Context) {
    private val delay = DelayAudioProcessor(enableCrossfade = true)
    private val compressor = VoiceCompressorProcessor()
    private var player: ExoPlayer? = null
    private val ui = Handler(Looper.getMainLooper())

    @Volatile var url: String? = null
        private set
    @Volatile var status: String = "parada"
        private set
    @Volatile private var currentVolume: Float = 0f
    private var retries = 0

    var onStatusChanged: ((String) -> Unit)? = null

    fun start(u: String, ua: String) {
        if (player != null && u == url) return
        val sameStation = (u == url)
        if (!sameStation) {
            delay.clearHistory()
        }
        stopInternal(preserveHistory = sameStation)
        url = u
        retries = 0
        build(u, ua)
    }

    fun switchStation(u: String, ua: String) {
        if (u == url && player != null) return
        delay.clearHistory()
        stopInternal(preserveHistory = false)
        url = u
        retries = 0
        build(u, ua)
    }

    private fun setStatus(s: String) {
        status = s
        ui.post { onStatusChanged?.invoke(s) }
    }

    private fun build(u: String, ua: String) {
        val renderers = object : DefaultRenderersFactory(ctx) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf<AudioProcessor>(delay, compressor))
                .build()
        }.setEnableDecoderFallback(true)

        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(18_000)

        val p = ExoPlayer.Builder(ctx, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .build()
        p.volume = currentVolume
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        retries = 0
                        setStatus("en directo")
                    }
                    Player.STATE_BUFFERING -> setStatus("conectando…")
                    Player.STATE_ENDED -> {
                        setStatus("la emisora ha cortado")
                        retry(u, ua)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val httpCode = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                setStatus("error: " + (if (httpCode != null) "HTTP $httpCode" else error.errorCodeName.removePrefix("ERROR_CODE_").lowercase()))
                retry(u, ua)
            }
        })
        p.setMediaItem(MediaItem.fromUri(u))
        p.prepare()
        p.playWhenReady = true
        player = p
    }

    private fun retry(u: String, ua: String) {
        // Conserva el historial grabado durante la reconexión para no perder el retardo
        delay.preserveOnReset = true
        delay.markDisconnect()
        player?.release()
        player = null
        retries++
        val waitMs = if (retries < 4) 2500L else 10_000L
        ui.postDelayed({
            if (url == u && player == null) build(u, ua)
        }, waitMs)
    }

    fun setDelay(sec: Float) {
        delay.delayMs = (sec * 1000).toLong().coerceAtLeast(0L)
    }

    fun setCompressor(mode: AudioCompressorMode) {
        compressor.mode = mode
    }

    fun historySeconds(): Float = delay.historySeconds()

    fun setVolume(vol: Float) {
        currentVolume = vol.coerceIn(0f, 1f)
        player?.volume = currentVolume
    }

    fun setAudible(on: Boolean) = setVolume(if (on) 1f else 0f)

    val isRunning get() = player != null

    private fun stopInternal(preserveHistory: Boolean) {
        ui.removeCallbacksAndMessages(null)
        delay.preserveOnReset = preserveHistory
        player?.release()
        player = null
    }

    fun stop() {
        stopInternal(preserveHistory = false)
        delay.clearHistory()
        url = null
        setStatus("parada")
    }
}
