package es.sincro.tv.player

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import es.sincro.tv.BufferProfile
import es.sincro.tv.net.Net
import kotlin.math.abs

/**
 * Motor de reproducción IPTV optimizado para Fire TV Stick (4K Max y 4K 1ª gen / AFTMM):
 * - LoadControl configurable para absorber bajones de VPN/Gluetun sin tirones.
 * - Evita FLAG_ALLOW_NON_IDR_KEYFRAMES (causa congelación tras el primer fotograma en Fire TV Stick 4K AFTMM / Fire OS 6).
 * - Selector opcional de decodificador de vídeo por software y fallback automático si el hardware se bloquea.
 * - Compresor/limitador dinámico de voz opcional en la pista de audio de TV (conmutable en caliente).
 * - Auto Frame Rate (50 Hz / 60 Hz) para eliminar el judder en fútbol europeo.
 */
@OptIn(UnstableApi::class)
object VideoConfig {

    /** Fire TV Stick 4K 1ª gen (AFTMM / mantis, Fire OS 6 = API 25) y dispositivos Android <= 8.0. */
    fun isLegacyFireTv(): Boolean =
        Build.VERSION.SDK_INT <= 26 || Build.MODEL.equals("AFTMM", ignoreCase = true)

    fun buildExoPlayer(
        ctx: Context,
        profile: BufferProfile,
        userAgent: String,
        preferSoftwareVideo: Boolean = false,
        audioCompressor: VoiceCompressorProcessor? = null,
    ): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                profile.minBufferMs,
                profile.maxBufferMs,
                profile.bufferForPlaybackMs,
                profile.bufferForPlaybackAfterRebufferMs,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(5_000, true)
            .build()

        // Nunca usar FLAG_ALLOW_NON_IDR_KEYFRAMES: en Fire TV Stick 4K 1ª gen (AFTMM / OMX.MTK.VIDEO.DECODER.AVC)
        // congela la imagen tras el primer fotograma aunque el buffer siga llenándose (ExoPlayer #5243).
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .apply {
                if (!isLegacyFireTv()) {
                    setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
                }
            }

        val codecSelector = MediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
            val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
            if (!preferSoftwareVideo || !mimeType.startsWith("video/", ignoreCase = true)) {
                all
            } else {
                all.sortedByDescending { info ->
                    info.softwareOnly ||
                        info.name.startsWith("OMX.google.", ignoreCase = true) ||
                        info.name.startsWith("c2.android.", ignoreCase = true)
                }
            }
        }

        val renderers = (
            if (audioCompressor != null) {
                object : DefaultRenderersFactory(ctx) {
                    override fun buildAudioSink(
                        context: Context,
                        enableFloatOutput: Boolean,
                        enableAudioTrackPlaybackParams: Boolean,
                    ): AudioSink = DefaultAudioSink.Builder(context)
                        .setAudioProcessors(arrayOf<AudioProcessor>(audioCompressor))
                        .build()
                }
            } else {
                DefaultRenderersFactory(ctx)
            }
            )
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)

        val httpFactory = OkHttpDataSource.Factory(Net.iptvStreamClient())
            .setUserAgent(userAgent)

        return ExoPlayer.Builder(ctx, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory, extractors))
            .build()
    }

    /**
     * Genera las variantes de URL de un stream Xtream priorizando la extensión [preferredExt] que ya funcionó
     * con este proveedor y evitando duplicados lentos (máximo 4 intentos rápidos en vez de 8).
     */
    fun variantsOf(url: String, preferredExt: String = ""): List<String> {
        val m = Regex("^(https?://[^/]+)/(?:live/)?([^/]+)/([^/]+)/(\\d+)(?:\\.(ts|m3u8))?$").find(url.trim())
            ?: return listOf(url.trim())
        val (host, u, p, id, origExt) = m.destructured
        val out = LinkedHashSet<String>()
        val firstExt = preferredExt.ifBlank { origExt.ifBlank { "ts" } }
        val otherExt = if (firstExt == "ts") "m3u8" else "ts"

        out += "$host/live/$u/$p/$id.$firstExt"
        out += url.trim()
        out += "$host/live/$u/$p/$id.$otherExt"
        out += "$host/$u/$p/$id"
        // Solo añade el cambio de esquema (http <-> https) para la primera extensión, para no multiplicar timeouts
        val swappedHost = if (host.startsWith("https://")) "http://" + host.removePrefix("https://") else "https://" + host.removePrefix("http://")
        out += "$swappedHost/live/$u/$p/$id.$firstExt"
        return out.toList()
    }

    fun detectExt(url: String): String = when {
        url.contains(".m3u8", true) -> "m3u8"
        url.contains(".ts", true) -> "ts"
        else -> ""
    }

    /**
     * Ajusta el modo de refresco de la pantalla (50 Hz vs 60 Hz) en Android 6+ (Fire TV Stick 4K Max = API 28)
     * manteniendo exactamente la resolución actual para eliminar tirones por conversión 50fps -> 60Hz.
     * Devuelve el refreshRate aplicado o null si no se cambió.
     */
    fun applyAutoFrameRate(activity: Activity, videoFps: Float): Float? {
        if (Build.VERSION.SDK_INT < 23 || videoFps <= 1f) return null
        val display = if (Build.VERSION.SDK_INT >= 30) activity.display else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay
        display ?: return null
        val cur = display.mode ?: return null
        val sameRes = display.supportedModes.filter {
            it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight
        }
        if (sameRes.size <= 1) return null

        // Busca múltiplo exacto del framerate del vídeo (25 -> 50 Hz, 50 -> 50 Hz, 29.97/59.94 -> 59.94/60 Hz, 24 -> 24/48 Hz)
        val best = sameRes.minByOrNull { mode ->
            val r = mode.refreshRate
            val mult1 = abs(r - videoFps)
            val mult2 = abs(r - videoFps * 2f)
            val err = minOf(mult1, mult2)
            // Preferencia ligera por 50/60 Hz frente a 25/30 Hz para fluidez del OSD
            err + if (r < 45f) 0.5f else 0f
        } ?: return null

        val err = minOf(abs(best.refreshRate - videoFps), abs(best.refreshRate - videoFps * 2f))
        if (err > 1.2f) return null
        if (best.modeId == cur.modeId) return null

        val lp = activity.window.attributes
        if (lp.preferredDisplayModeId != best.modeId) {
            lp.preferredDisplayModeId = best.modeId
            activity.window.attributes = lp
            return best.refreshRate
        }
        return null
    }

    fun resetFrameRate(activity: Activity) {
        if (Build.VERSION.SDK_INT < 23) return
        val lp = activity.window.attributes
        if (lp.preferredDisplayModeId != 0) {
            lp.preferredDisplayModeId = 0
            activity.window.attributes = lp
        }
    }

    fun currentRefreshRate(activity: Activity): Float {
        val display: Display? = if (Build.VERSION.SDK_INT >= 30) activity.display
        else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay
        return display?.refreshRate ?: 0f
    }
}
