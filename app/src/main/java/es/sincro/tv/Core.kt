package es.sincro.tv

import android.content.Context
import es.sincro.tv.data.Channel
import es.sincro.tv.data.Follow
import es.sincro.tv.data.LiveGuide
import es.sincro.tv.data.Names
import es.sincro.tv.data.Playlist
import es.sincro.tv.data.SincroDb
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

const val COPE_URL = "https://net2-cope-rrcast.flumotion.com/cope/net2.mp3"
const val OLD_DEFAULT_COUNTRIES = "16,2,19,17,4,18,1,44,61,10,33,35,60,21,22"
const val OLD_COPE_URL = "https://flucast-b02-06.flumotion.com/cope/net1.mp3"

enum class NetworkMode(val id: String, val label: String) {
    AUTO("auto", "Automático (Gluetun → VPN Fire TV)"),
    GLUETUN("gluetun", "Solo Raspberry (Gluetun)"),
    WIREGUARD("wireguard", "Solo VPN en Fire TV"),
    DIRECT("direct", "Directo sin VPN");

    companion object {
        fun fromId(id: String?): NetworkMode = values().firstOrNull { it.id == id } ?: AUTO
    }
}

enum class BufferProfile(
    val id: String,
    val label: String,
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val bufferForPlaybackMs: Int,
    val bufferForPlaybackAfterRebufferMs: Int,
) {
    LOW("low", "Baja latencia (5 s)", 5_000, 15_000, 1_500, 2_500),
    BALANCED("balanced", "Equilibrado (12 s)", 12_000, 30_000, 2_500, 4_000),
    HIGH("high", "Anti-tirones (22 s)", 22_000, 50_000, 4_000, 6_000);

    companion object {
        fun fromId(id: String?): BufferProfile = values().firstOrNull { it.id == id } ?: BALANCED
    }
}

enum class AudioMixMode(val id: String, val label: String, val tvVolume: Float, val radioVolume: Float) {
    RADIO_ONLY("radio", "Solo radio", 0f, 1f),
    RADIO_AMBIENT("ambient", "Radio + estadio", 0.18f, 1f),
    TV_ONLY("tv", "Solo tele", 1f, 0f);

    fun next(): AudioMixMode = when (this) {
        RADIO_ONLY -> RADIO_AMBIENT
        RADIO_AMBIENT -> TV_ONLY
        TV_ONLY -> RADIO_ONLY
    }

    companion object {
        fun fromId(id: String?): AudioMixMode = values().firstOrNull { it.id == id } ?: RADIO_ONLY
    }
}

enum class AudioCompressorMode(val id: String, val label: String, val shortLabel: String) {
    OFF("off", "Apagado (original)", "OFF"),
    BALANCED("balanced", "Suave (deportes)", "Suave"),
    NIGHT("night", "Fuerte (modo noche)", "Fuerte");

    fun next(): AudioCompressorMode = when (this) {
        OFF -> BALANCED
        BALANCED -> NIGHT
        NIGHT -> OFF
    }

    companion object {
        fun fromId(id: String?): AudioCompressorMode = values().firstOrNull { it.id == id } ?: OFF
    }
}

data class RadioPreset(val id: String, val name: String, val url: String) {
    companion object {
        val BUILTIN = listOf(
            RadioPreset("cope", "COPE Tiempo de Juego", COPE_URL),
            RadioPreset("ser", "Cadena SER Carrusel", "https://playerservices.streamtheworld.com/api/livestream-redirect/CADENASER.mp3"),
            RadioPreset("ondacero", "Onda Cero Radioestadio", "https://atres-live.ondacero.es/live/ondacero/bitrate_1.m3u8"),
            RadioPreset("marca", "Radio Marca", "https://playerservices.streamtheworld.com/api/livestream-redirect/RADIOMARCA_NACIONAL.mp3"),
            RadioPreset("rne", "RNE Tablero Deportivo", "https://d20quo4didcqmz.cloudfront.net/hls-live/rne_r1-madrid/master.m3u8"),
        )
    }
}

data class VpnProfile(
    val id: String,
    val name: String,
    val country: String,
    val conf: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("country", country)
        .put("conf", conf)

    companion object {
        fun fromJson(o: JSONObject): VpnProfile? {
            val conf = o.optString("conf")
            if (conf.isBlank()) return null
            val id = o.optString("id").ifBlank { "p_${conf.hashCode().toUInt()}" }
            val name = o.optString("name").ifBlank { "Perfil WireGuard" }
            val country = o.optString("country")
            return VpnProfile(id, name, country, conf)
        }
    }
}

object Http {
    const val UA = "VLC/3.0.20 LibVLC/3.0.20"
    /** Identificaciones de reproductor que se prueban con el proveedor, en este orden. */
    val PLAYER_UAS = listOf(UA, "TiviMate/5.1.6 (Android 11)", "okhttp/4.12.0", "IPTVSmartersPlayer")
    const val WEB_UA = "Mozilla/5.0 (Linux; Android 11; AFTKA) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    val client: OkHttpClient = OkHttpClient.Builder()
        .addNetworkInterceptor { chain ->
            chain.proceed(chain.request()).also { Clock.fromHttpDate(it.header("Date")) }
        }
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
}

class Prefs(ctx: Context, private val db: SincroDb) {
    private val sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    private fun str(k: String, d: String = "") = sp.getString(k, d) ?: d
    private fun put(k: String, v: String) = sp.edit().putString(k, v).apply()

    // PIN de sesión para proteger exportación de claves en red local
    val sessionPin: String = "%04d".format(SecureRandom().nextInt(10000))

    var m3u: String get() = str("m3u"); set(v) = put("m3u", v)
    var wg: String get() = str("wg"); set(v) = put("wg", v)

    var radioUrl: String
        get() = str("radio", COPE_URL).let { if (it == OLD_COPE_URL) COPE_URL else it }
        set(v) = put("radio", v)
    var radioName: String
        get() = str("radioName", "COPE Tiempo de Juego").let { if (it == "COPE") "COPE Tiempo de Juego" else it }
        set(v) = put("radioName", v)

    var team: String get() = str("team"); set(v) = put("team", v)
    var countries: String
        get() = str("countries", LiveGuide.ALL_COUNTRIES).let { if (it == OLD_DEFAULT_COUNTRIES) LiveGuide.ALL_COUNTRIES else it }
        set(v) = put("countries", v)
    var sports: String get() = str("sports", ""); set(v) = put("sports", v)
    var knownSports: String get() = str("knownSports", ""); set(v) = put("knownSports", v)
    var onlyTeams: Boolean get() = sp.getBoolean("onlyTeams", true); set(v) = sp.edit().putBoolean("onlyTeams", v).apply()
    var leagues: String get() = str("leagues", Follow.DEFAULT_LEAGUES); set(v) = put("leagues", v)

    /** "liveguide" o "futbolenlatv" */
    var guide: String get() = str("guide", "liveguide"); set(v) = put("guide", v)
    var delay: Float get() = sp.getFloat("delay", 30f); set(v) = sp.edit().putFloat("delay", v).apply()
    var autoAdjust: Boolean get() = sp.getBoolean("autoAdjust", true); set(v) = sp.edit().putBoolean("autoAdjust", v).apply()

    /** Audio mix: radio solo, radio + ambiente estadio, o tele solo. */
    var audioMixMode: AudioMixMode
        get() {
            val raw = str("audioMixMode")
            if (raw.isNotBlank()) return AudioMixMode.fromId(raw)
            return if (sp.getBoolean("radioOn", true)) AudioMixMode.RADIO_ONLY else AudioMixMode.TV_ONLY
        }
        set(v) {
            sp.edit()
                .putString("audioMixMode", v.id)
                .putBoolean("radioOn", v != AudioMixMode.TV_ONLY)
                .apply()
        }

    var radioOn: Boolean
        get() = audioMixMode != AudioMixMode.TV_ONLY
        set(v) {
            audioMixMode = if (v) AudioMixMode.RADIO_ONLY else AudioMixMode.TV_ONLY
        }

    var ambientVolume: Float
        get() = sp.getFloat("ambientVolume", 0.18f).coerceIn(0.05f, 0.5f)
        set(v) = sp.edit().putFloat("ambientVolume", v.coerceIn(0.05f, 0.5f)).apply()

    var audioCompressor: AudioCompressorMode
        get() = AudioCompressorMode.fromId(str("audioCompressor", AudioCompressorMode.OFF.id))
        set(v) = put("audioCompressor", v.id)

    /** Modo de red v2: AUTO, GLUETUN, WIREGUARD, DIRECT */
    var networkMode: NetworkMode
        get() {
            val raw = str("networkMode")
            if (raw.isNotBlank()) return NetworkMode.fromId(raw)
            return if (sp.getBoolean("useProxy", false) && proxy.isNotBlank()) NetworkMode.AUTO else NetworkMode.WIREGUARD
        }
        set(v) {
            sp.edit()
                .putString("networkMode", v.id)
                .putBoolean("useProxy", v == NetworkMode.AUTO || v == NetworkMode.GLUETUN)
                .apply()
        }

    /** Proxy HTTP de Gluetun en la Raspberry, ej. "192.168.0.12:8888". */
    var proxy: String get() = str("proxy"); set(v) = put("proxy", v)

    /** Control Server HTTP de Gluetun, ej. "192.168.0.12:8000" (vacío = inferir mismo host:8000). */
    var gluetunControl: String get() = str("gluetunControl"); set(v) = put("gluetunControl", v)
    var gluetunApiKey: String get() = str("gluetunApiKey"); set(v) = put("gluetunApiKey", v)

    var useProxy: Boolean
        get() = networkMode == NetworkMode.AUTO || networkMode == NetworkMode.GLUETUN
        set(v) {
            networkMode = if (v) NetworkMode.AUTO else NetworkMode.WIREGUARD
        }

    /** Perfil de buffer de ExoPlayer. */
    var bufferProfile: BufferProfile
        get() = BufferProfile.fromId(str("bufferProfile", BufferProfile.BALANCED.id))
        set(v) = put("bufferProfile", v.id)

    /** Auto Frame Rate (50 Hz / 60 Hz) en Fire TV. */
    var autoFrameRate: Boolean get() = sp.getBoolean("autoFrameRate", true); set(v) = sp.edit().putBoolean("autoFrameRate", v).apply()

    /** Mostrar estadísticas técnicas en el reproductor. */
    var showStats: Boolean get() = sp.getBoolean("showStats", false); set(v) = sp.edit().putBoolean("showStats", v).apply()

    /** Decodificador de vídeo por software (ajuste local por dispositivo, útil para Fire TV Stick 4K 1ª gen / AFTMM). */
    var softwareVideoDecoder: Boolean get() = sp.getBoolean("softwareVideoDecoder", false); set(v) = sp.edit().putBoolean("softwareVideoDecoder", v).apply()

    /** Formato preferido recordado por el reproductor ("ts" o "m3u8"). */
    var preferredStreamExt: String get() = str("preferredStreamExt", ""); set(v) = put("preferredStreamExt", v)

    /** Perfiles WireGuard múltiples y selector Proton. */
    var activeVpnProfileId: String get() = str("activeVpnProfileId", ""); set(v) = put("activeVpnProfileId", v)
    /** Etiqueta legible del servidor WireGuard activo (ej. "Francia · FR#184 · Marseille"). */
    var activeProtonLabel: String get() = str("activeProtonLabel", ""); set(v) = put("activeProtonLabel", v)

    /** Sincronización centralizada con el servidor `sincro-sync` en la Raspberry Pi (ej. "http://192.168.0.12:8085"). */
    var syncUrl: String get() = str("syncUrl", ""); set(v) = put("syncUrl", v)
    var syncToken: String get() = str("syncToken", ""); set(v) = put("syncToken", v)
    var syncRevision: Long get() = sp.getLong("syncRevision", 0L); set(v) = sp.edit().putLong("syncRevision", v).apply()
    var syncLastHash: String get() = str("syncLastHash", ""); set(v) = put("syncLastHash", v)
    var syncLastAt: Long get() = sp.getLong("syncLastAt", 0L); set(v) = sp.edit().putLong("syncLastAt", v).apply()
    var syncLastMsg: String get() = str("syncLastMsg", ""); set(v) = put("syncLastMsg", v)

    /** Últimos servidores Proton elegidos desde el catálogo (hasta 6), para acceso rápido en 1 clic. */
    fun recentProtonServers(): List<es.sincro.tv.net.ProtonCatalog.Server> {
        val raw = str("recentProton", "[]")
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { es.sincro.tv.net.ProtonCatalog.Server.fromJson(arr.getJSONObject(it)) }
        } catch (_: Exception) { emptyList() }
    }

    fun recordRecentProtonServer(srv: es.sincro.tv.net.ProtonCatalog.Server) {
        val cur = listOf(srv) + recentProtonServers().filterNot { it.name == srv.name && it.ip == srv.ip }
        val arr = JSONArray()
        cur.take(6).forEach { arr.put(it.toJson()) }
        put("recentProton", arr.toString())
    }

    /** Devuelve una configuración WireGuard base (con PrivateKey) para generar túneles hacia cualquier servidor Proton. */
    fun protonBaseConf(): String? {
        val cand = listOf(wg) + vpnProfiles().map { it.conf }
        return cand.firstOrNull { it.contains("PrivateKey", ignoreCase = true) }
    }

    /** Selecciona un servidor del catálogo de Proton reutilizando tu PrivateKey base. */
    fun selectProtonServer(srv: es.sincro.tv.net.ProtonCatalog.Server) {
        val base = protonBaseConf()
            ?: throw IllegalStateException("Sube primero un fichero .conf de Proton en Ajustes para usar el selector de servidores.")
        val generated = es.sincro.tv.net.ProtonCatalog.buildConfFor(base, srv)
        wg = generated
        activeVpnProfileId = "proton:${srv.name}"
        activeProtonLabel = srv.fullLabel
        recordRecentProtonServer(srv)
    }

    var requirePinForSecrets: Boolean get() = sp.getBoolean("requirePinForSecrets", true); set(v) = sp.edit().putBoolean("requirePinForSecrets", v).apply()

    var lastOfferedUpdate: Int get() = sp.getInt("lastOfferedUpdate", 0); set(v) = sp.edit().putInt("lastOfferedUpdate", v).apply()

    private val legacyMapFile = File(ctx.filesDir, "asignaciones.json")

    init {
        if (!sp.getBoolean("followDefaults1", false)) {
            sp.edit()
                .putString("team", Follow.DEFAULT_TEAMS)
                .putString("leagues", Follow.DEFAULT_LEAGUES)
                .putBoolean("onlyTeams", true)
                .putBoolean("followDefaults1", true)
                .apply()
        }
        migrateLegacyMappingsIfNeeded()
        migrateSingleWgToProfilesIfNeeded()
    }

    private fun migrateLegacyMappingsIfNeeded() {
        if (sp.getBoolean("migratedMapsSql", false)) return
        val legacy = try {
            if (legacyMapFile.exists()) JSONObject(legacyMapFile.readText())
            else str("maps", "").takeIf { it.startsWith("{") }?.let { JSONObject(it) }
        } catch (_: Exception) { null }
        if (legacy != null && legacy.length() > 0) {
            val bulk = LinkedHashMap<String, List<Channel>>()
            val keys = legacy.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val list = parseChannelList(legacy.opt(k))
                if (list.isNotEmpty()) bulk[k] = list
            }
            if (bulk.isNotEmpty()) db.setMappingsBulkRaw(bulk)
        }
        sp.edit().putBoolean("migratedMapsSql", true).apply()
    }

    private fun migrateSingleWgToProfilesIfNeeded() {
        if (wg.isNotBlank() && vpnProfiles().isEmpty()) {
            val name = extractWgCommentName(wg) ?: "Proton principal"
            val p = VpnProfile("default", name, "", wg)
            saveVpnProfiles(listOf(p))
            activeVpnProfileId = p.id
        }
    }

    fun vpnProfiles(): List<VpnProfile> {
        val raw = str("vpnProfiles", "[]")
        val list = try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { VpnProfile.fromJson(arr.getJSONObject(it)) }
        } catch (_: Exception) { emptyList() }
        if (list.isEmpty() && wg.isNotBlank()) {
            return listOf(VpnProfile("default", extractWgCommentName(wg) ?: "Proton principal", "", wg))
        }
        return list
    }

    fun saveVpnProfiles(list: List<VpnProfile>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        put("vpnProfiles", arr.toString())
        val active = list.firstOrNull { it.id == activeVpnProfileId } ?: list.firstOrNull()
        activeVpnProfileId = active?.id.orEmpty()
        wg = active?.conf.orEmpty()
    }

    fun addOrUpdateVpnProfile(name: String, country: String, conf: String, id: String? = null): VpnProfile {
        val cur = vpnProfiles().toMutableList()
        val pid = id?.takeIf { it.isNotBlank() } ?: "p_${System.currentTimeMillis()}"
        val cleanName = name.trim().ifBlank { extractWgCommentName(conf) ?: "Proton ${cur.size + 1}" }
        val profile = VpnProfile(pid, cleanName, country.trim(), conf.trim())
        val idx = cur.indexOfFirst { it.id == pid }
        if (idx >= 0) cur[idx] = profile else cur += profile
        activeVpnProfileId = profile.id
        saveVpnProfiles(cur)
        return profile
    }

    fun selectVpnProfile(id: String): VpnProfile? {
        val list = vpnProfiles()
        val found = list.firstOrNull { it.id == id } ?: return null
        activeVpnProfileId = found.id
        activeProtonLabel = found.name
        wg = found.conf
        return found
    }

    fun deleteVpnProfile(id: String) {
        val rest = vpnProfiles().filterNot { it.id == id }
        saveVpnProfiles(rest)
    }

    fun activeVpnProfile(): VpnProfile? {
        val list = vpnProfiles()
        return list.firstOrNull { it.id == activeVpnProfileId } ?: list.firstOrNull()
    }

    /** Clave del canal de la guía: "#2510" o "=nombre normalizado". */
    fun mapKey(siteName: String): String = mapKeyOf(siteName)

    @Volatile private var mappedKeysCache: Set<String>? = null

    private fun mappedKeys(): Set<String> = mappedKeysCache ?: db.mappedSiteKeys().also { mappedKeysCache = it }

    fun invalidateMappedCache() { mappedKeysCache = null }

    /** Comprobación O(1) en memoria: evita miles de consultas SQLite al mostrar la lista «Todo». */
    fun hasMapping(siteName: String): Boolean {
        val ks = mappedKeys()
        if (siteName.startsWith("#")) return siteName in ks
        return mapKey(siteName) in ks || Names.key(siteName) in ks
    }

    fun mappings(siteName: String): List<Channel> {
        if (!hasMapping(siteName)) return emptyList()
        if (siteName.startsWith("#")) return db.getMappings(siteName)
        return db.getMappings(mapKey(siteName)).ifEmpty { db.getMappings(Names.key(siteName)) }
    }

    fun mapping(siteName: String): Channel? = mappings(siteName).firstOrNull()

    fun setMappings(siteName: String, list: List<Channel>) {
        if (!siteName.startsWith("#")) db.removeMapping(Names.key(siteName))
        db.setMappings(mapKey(siteName), list)
        mappedKeysCache = null
    }

    fun setMappingsBulk(all: Map<String, List<Channel>>) {
        if (all.isEmpty()) return
        db.setMappingsBulkRaw(all.mapKeys { mapKey(it.key) })
        mappedKeysCache = null
    }

    fun setMapping(siteName: String, ch: Channel) =
        setMappings(siteName, listOf(ch) + mappings(siteName).filter { it.url != ch.url })

    fun rememberIfEmpty(siteName: String, ch: Channel) {
        if (!hasMapping(siteName)) setMappings(siteName, listOf(ch))
    }

    fun clearMappings() {
        db.clearMappings()
        mappedKeysCache = null
    }

    fun mappingCount(): Int = mappedKeys().size

    // ---------- Copia de seguridad (compatible v1 y v2) ----------

    fun exportJson(includeSecrets: Boolean, appVersion: String): JSONObject {
        val c = JSONObject()
        if (includeSecrets) {
            c.put("m3u", m3u)
            c.put("wg", wg)
            c.put("gluetunApiKey", gluetunApiKey)
            c.put("syncToken", syncToken)
            val profilesArr = JSONArray()
            vpnProfiles().forEach { profilesArr.put(it.toJson()) }
            c.put("vpnProfiles", profilesArr)
            c.put("activeVpnProfileId", activeVpnProfileId)
        }
        c.put("radio", radioUrl)
            .put("radioName", radioName)
            .put("delay", delay.toDouble())
            .put("radioOn", radioOn)
            .put("audioMixMode", audioMixMode.id)
            .put("ambientVolume", ambientVolume.toDouble())
            .put("audioCompressor", audioCompressor.id)
            .put("autoAdjust", autoAdjust)
            .put("team", team)
            .put("leagues", leagues)
            .put("sports", sports)
            .put("knownSports", knownSports)
            .put("onlyTeams", onlyTeams)
            .put("countries", countries)
            .put("guide", guide)
            .put("proxy", proxy)
            .put("useProxy", useProxy)
            .put("networkMode", networkMode.id)
            .put("gluetunControl", gluetunControl)
            .put("bufferProfile", bufferProfile.id)
            .put("autoFrameRate", autoFrameRate)
            .put("showStats", showStats)
            .put("preferredStreamExt", preferredStreamExt)
            .put("activeProtonLabel", activeProtonLabel)
            .put("syncUrl", syncUrl)
        return JSONObject()
            .put("app", "sincro-tv")
            .put("formato", 2)
            .put("version", appVersion)
            .put("conSecretos", includeSecrets)
            .put("ajustes", c)
            .put("asignaciones", db.exportMappingsJson())
    }

    fun importJson(o: JSONObject): List<String> {
        require(o.optString("app") == "sincro-tv") { "este fichero no es una copia de Sincro TV" }
        val c = o.optJSONObject("ajustes") ?: JSONObject()
        val done = mutableListOf<String>()
        fun has(k: String) = c.has(k) && !c.isNull(k)

        if (has("m3u") && c.optString("m3u").isNotBlank()) { m3u = c.optString("m3u"); done += "lista de canales" }
        if (has("vpnProfiles")) {
            val arr = c.optJSONArray("vpnProfiles")
            if (arr != null && arr.length() > 0) {
                val parsed = (0 until arr.length()).mapNotNull { VpnProfile.fromJson(arr.getJSONObject(it)) }
                if (parsed.isNotEmpty()) {
                    activeVpnProfileId = c.optString("activeVpnProfileId", parsed.first().id)
                    saveVpnProfiles(parsed)
                    done += "${parsed.size} perfil(es) VPN"
                }
            }
        } else if (has("wg") && c.optString("wg").isNotBlank()) {
            addOrUpdateVpnProfile(extractWgCommentName(c.optString("wg")) ?: "Proton importado", "", c.optString("wg"), id = "default")
            done += "VPN de Proton"
        }
        if (has("radio")) { radioUrl = c.optString("radio"); radioName = c.optString("radioName", radioName); done += "emisora" }
        if (has("delay")) { delay = c.optDouble("delay", delay.toDouble()).toFloat(); done += "retardo de la radio" }
        if (has("audioMixMode")) audioMixMode = AudioMixMode.fromId(c.optString("audioMixMode"))
        else if (has("radioOn")) radioOn = c.optBoolean("radioOn", radioOn)
        if (has("ambientVolume")) ambientVolume = c.optDouble("ambientVolume", 0.18).toFloat()
        if (has("audioCompressor")) audioCompressor = AudioCompressorMode.fromId(c.optString("audioCompressor"))
        if (has("autoAdjust")) autoAdjust = c.optBoolean("autoAdjust", autoAdjust)
        if (has("team")) team = c.optString("team")
        if (has("leagues")) leagues = c.optString("leagues")
        if (has("team") || has("leagues")) done += "ligas y equipos"
        if (has("sports")) sports = c.optString("sports")
        if (has("knownSports")) knownSports = c.optString("knownSports")
        if (has("onlyTeams")) onlyTeams = c.optBoolean("onlyTeams", onlyTeams)
        if (has("countries")) { countries = c.optString("countries"); done += "países" }
        if (has("guide")) guide = c.optString("guide")
        if (has("proxy")) {
            proxy = c.optString("proxy")
            if (has("gluetunControl")) gluetunControl = c.optString("gluetunControl")
            if (has("gluetunApiKey")) gluetunApiKey = c.optString("gluetunApiKey")
            if (has("networkMode")) networkMode = NetworkMode.fromId(c.optString("networkMode"))
            else useProxy = c.optBoolean("useProxy", false) && proxy.isNotBlank()
            done += "Raspberry/Gluetun"
        } else if (has("networkMode")) {
            networkMode = NetworkMode.fromId(c.optString("networkMode"))
        }
        if (has("bufferProfile")) bufferProfile = BufferProfile.fromId(c.optString("bufferProfile"))
        if (has("autoFrameRate")) autoFrameRate = c.optBoolean("autoFrameRate", true)
        if (has("showStats")) showStats = c.optBoolean("showStats", false)
        if (has("preferredStreamExt")) preferredStreamExt = c.optString("preferredStreamExt")
        if (has("activeProtonLabel")) activeProtonLabel = c.optString("activeProtonLabel")
        if (has("syncUrl") && c.optString("syncUrl").isNotBlank()) syncUrl = c.optString("syncUrl")
        if (has("syncToken") && c.optString("syncToken").isNotBlank()) syncToken = c.optString("syncToken")

        o.optJSONObject("asignaciones")?.let { asg ->
            val bulk = LinkedHashMap<String, List<Channel>>()
            val keys = asg.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val list = parseChannelList(asg.opt(k))
                if (list.isNotEmpty()) bulk[k] = list
            }
            db.clearMappings()
            db.setMappingsBulkRaw(bulk)
            mappedKeysCache = null
            done += "${bulk.size} asignaciones de canales"
        }
        sp.edit().putBoolean("followDefaults1", true).apply()
        return done
    }

    companion object {
        fun mapKeyOf(siteName: String): String =
            if (siteName.startsWith("#")) siteName
            else "=" + java.text.Normalizer.normalize(siteName.lowercase().trim(), java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "")
                .replace(Regex("[^a-z0-9+]+"), " ")
                .trim()

        fun parseChannelList(v: Any?): List<Channel> = when (v) {
            is JSONArray -> (0 until v.length()).mapNotNull { v.optJSONObject(it) }
                .map { Channel(it.optString("name"), it.optString("group"), it.optString("url")) }
            is JSONObject -> listOf(Channel(v.optString("name"), v.optString("group"), v.optString("url")))
            else -> emptyList()
        }.filter { it.url.isNotBlank() && !Playlist.isHeader(it.name) }

        fun extractWgCommentName(conf: String): String? {
            // Busca comentario típico de Proton: "# FR#465" o "# ES#12"
            val m = Regex("(?m)^\\s*#\\s*([A-Z]{2}#[0-9A-Za-z-]+)").find(conf)
            if (m != null) return "Proton ${m.groupValues[1]}"
            val ep = Regex("(?im)^\\s*Endpoint\\s*=\\s*([^:\\s]+)").find(conf)?.groupValues?.get(1)
            return ep?.let { "WireGuard ($it)" }
        }
    }
}

fun writeAtomic(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(file)) {
        file.writeText(text)
        tmp.delete()
    }
}

fun lanAddress(): String? = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") && !it.name.startsWith("wg") }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
} catch (_: Exception) { null }

fun fmtSec(v: Float): String = String.format(java.util.Locale("es", "ES"), "%.1f", v)

/**
 * Hora real. Si el reloj del aparato va mal (proyectores y cajas sin hora automática),
 * se corrige con la hora que mandan los servidores en cada respuesta.
 */
object Clock {
    @Volatile var offsetMs = 0L
        private set
    @Volatile var known = false
        private set

    fun now(): Long = System.currentTimeMillis() + offsetMs

    /** Zona horaria local del dispositivo (o Europe/Madrid si no está definida). */
    fun localZone(): java.util.TimeZone =
        java.util.TimeZone.getDefault() ?: java.util.TimeZone.getTimeZone("Europe/Madrid")

    /** Ahora mismo en la zona horaria local del dispositivo. */
    fun local(): java.util.Calendar =
        java.util.Calendar.getInstance(localZone()).apply { timeInMillis = now() }

    /** Ahora mismo en hora de España (Europe/Madrid). */
    fun madrid(): java.util.Calendar =
        java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Europe/Madrid")).apply { timeInMillis = now() }

    /** Cabecera HTTP "Date" (p. ej. "Thu, 12 Nov 2026 19:30:00 GMT"). */
    fun fromHttpDate(h: String?) {
        if (h.isNullOrBlank()) return
        val server = try {
            java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }.parse(h)?.time
        } catch (_: Exception) { null } ?: return
        val diff = server - System.currentTimeMillis()
        offsetMs = if (kotlin.math.abs(diff) > 120_000) diff else 0
        known = true
    }

    val wrong get() = kotlin.math.abs(offsetMs) > 120_000

    fun describe(): String {
        val m = (kotlin.math.abs(offsetMs) + 30_000) / 60_000
        val d = m / 1440; val h = (m % 1440) / 60; val mm = m % 60
        val parts = buildList {
            if (d > 0) add("$d día" + if (d > 1) "s" else "")
            if (h > 0) add("$h h")
            if (d == 0L && mm > 0) add("$mm min")
        }
        return "va " + parts.joinToString(" y ") + if (offsetMs > 0) " por detrás" else " por delante"
    }
}
