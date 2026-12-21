package es.sincro.tv.player

import es.sincro.tv.AudioCompressorMode
import es.sincro.tv.AudioMixMode
import es.sincro.tv.BufferProfile
import es.sincro.tv.data.Channel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bus de estado y control en directo entre [PlayerActivity] y el servidor web móvil (/mando).
 */
object PlayerStateBus {
    data class AudioTrackInfo(
        val id: String,          // "groupIdx:trackIdx"
        val label: String,       // "Español · AC3 5.1"
        val selected: Boolean,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("label", label)
            .put("selected", selected)
    }

    data class Stats(
        val width: Int = 0,
        val height: Int = 0,
        val fps: Float = 0f,
        val displayHz: Float = 0f,
        val videoCodec: String = "",
        val audioCodec: String = "",
        val bitrateKbps: Int = 0,
        val bufferSec: Float = 0f,
        val route: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("w", width)
            .put("h", height)
            .put("fps", fps.toDouble())
            .put("hz", displayHz.toDouble())
            .put("vcodec", videoCodec)
            .put("acodec", audioCodec)
            .put("kbps", bitrateKbps)
            .put("buf", bufferSec.toDouble())
            .put("route", route)
    }

    data class Snapshot(
        val playing: Boolean = false,
        val title: String = "",
        val channels: List<Channel> = emptyList(),
        val channelIndex: Int = 0,
        val audioTracks: List<AudioTrackInfo> = emptyList(),
        val radioName: String = "",
        val radioUrl: String = "",
        val radioStatus: String = "parada",
        val delaySec: Float = 30f,
        val historySec: Float = 0f,
        val audioMix: AudioMixMode = AudioMixMode.RADIO_ONLY,
        val audioCompressor: AudioCompressorMode = AudioCompressorMode.OFF,
        val bufferProfile: BufferProfile = BufferProfile.BALANCED,
        val autoFrameRate: Boolean = true,
        val showStats: Boolean = false,
        val syncWaiting: Boolean = false,
        val stats: Stats = Stats(),
    ) {
        fun toJson(): JSONObject {
            val chArr = JSONArray()
            channels.forEachIndexed { idx, c ->
                chArr.put(
                    JSONObject()
                        .put("i", idx)
                        .put("n", c.name)
                        .put("g", c.group)
                        .put("q", c.qualityBadge() ?: ""),
                )
            }
            val trArr = JSONArray()
            audioTracks.forEach { trArr.put(it.toJson()) }
            return JSONObject()
                .put("playing", playing)
                .put("title", title)
                .put("channelIndex", channelIndex)
                .put("channels", chArr)
                .put("audioTracks", trArr)
                .put("radioName", radioName)
                .put("radioUrl", radioUrl)
                .put("radioStatus", radioStatus)
                .put("delay", delaySec.toDouble())
                .put("history", historySec.toDouble())
                .put("audioMix", audioMix.id)
                .put("audioMixLabel", audioMix.label)
                .put("audioCompressor", audioCompressor.id)
                .put("audioCompressorLabel", audioCompressor.label)
                .put("bufferProfile", bufferProfile.id)
                .put("afr", autoFrameRate)
                .put("showStats", showStats)
                .put("syncWaiting", syncWaiting)
                .put("stats", stats.toJson())
        }
    }

    interface Controller {
        fun currentSnapshot(): Snapshot
        fun adjustDelay(deltaSec: Float)
        fun setDelayExact(sec: Float)
        fun syncTap()
        fun setAudioMix(mode: AudioMixMode)
        fun setAudioCompressor(mode: AudioCompressorMode)
        fun selectChannel(index: Int)
        fun selectAudioTrack(trackId: String)
        fun switchRadio(name: String, url: String)
        fun setBufferProfile(profile: BufferProfile)
        fun toggleAfr()
        fun toggleStats()
        fun reloadVideoForNewNetwork()
    }

    @Volatile var controller: Controller? = null
    /** Marca de tiempo al salir del reproductor, para absorber dobles pulsaciones de Atrás en MainActivity. */
    @Volatile var lastExitRealtimeMs: Long = 0L

    fun snapshot(): Snapshot = controller?.currentSnapshot() ?: Snapshot(playing = false)
}
