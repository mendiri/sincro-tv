package es.sincro.tv.data

import es.sincro.tv.App
import java.text.Normalizer
import kotlin.concurrent.thread

/**
 * Motor de autoasignación v2.2:
 * - Usa NFKD (entiende superíndices ᴿᴬᵂ, ᴴᴰ, ᵁᴴᴰ, ³⁸⁴⁰ᴾ, ⁶⁰ᶠᵖˢ).
 * - Reconoce alias deportivos (M.LALIGA, M.DEPORTES, #VAMOS, Ellas Vamos, Bar M2..M4, BBC One/Two, Sportitalia…).
 * - Combina dial sin número y dial "1" (p. ej. Movistar Liga de Campeones + M. Liga de Campeones 1).
 * - Filtra canales basura/PPV vacíos ("NO EVENT", "Next |") y timeshift ("+1"), pero acepta los multis "[LIVEEVENT]".
 * - Ordena siempre poniendo primero los streams más nítidos y estables (RAW 50/60fps, FHD, HEVC, UHD) y al final SD/backup.
 */
object AutoAssign {
    @Volatile var running = false; private set
    @Volatile var done = 0; private set
    @Volatile var total = 0; private set
    @Volatile var assigned = 0; private set
    @Volatile var error: String? = null; private set

    private val VARIANT = setOf(
        "hd", "fhd", "uhd", "sd", "4k", "8k", "hevc", "h265", "h264", "1080", "1080p", "720", "720p", "3840p", "2160p", "1920p",
        "50fps", "60fps", "raw", "vip", "backup", "bkp", "bk", "multi", "audio", "hdr", "lq", "hq", "ultra", "tv", "channel", "int",
        "gold", "plus", "live", "liveevent", "exclusive", "ppv",
    )

    private val TIMESHIFT = Regex("(?<![A-Za-z0-9])\\+\\s?\\d+\\s*[Hh]?\\b")
    private val EMPTY_PPV = Regex("(?i)\\bno\\s+event\\b|^next\\s*\\||\\b8k\\s+exclusive\\b")

    fun isTimeshift(name: String): Boolean = TIMESHIFT.containsMatchIn(name)
    fun isEmptyPpv(name: String): Boolean = EMPTY_PPV.containsMatchIn(name)

    /** Variantes equivalentes conocidas para canales deportivos españoles y europeos que cambian de marca. */
    private fun aliasQueries(name: String, countryId: String?): List<String> {
        val norm = Names.normalize(name)
        val out = ArrayList<String>(2)
        if (countryId == "16" || countryId == null) {
            when (norm) {
                "movistar vamos" -> out += "vamos"
                "ellas vamos" -> out += "movistar ellas vamos"
                "andalucia tv" -> out += "canal sur andalucia"
                "tve 1" -> out += "la 1"
                "tve 2" -> out += "la 2"
                "la 1" -> out += "tve 1"
                "la 2" -> out += "tve 2"
                "la liga 1 2 3 tv", "laliga 1 2 3 tv" -> out += "laliga tv hypermotion"
            }
        }
        return out
    }

    fun clearMatches(idx: ChannelIndex, name: String, countryId: String? = null): List<Channel> {
        val wantUhd = Regex("(?i)\\b(uhd|4k|3840p)\\b").containsMatchIn(Normalizer.normalize(name, Normalizer.Form.NFKD))
        val collected = LinkedHashMap<String, Channel>()

        fun addAll(list: List<Channel>) {
            for (ch in list) {
                if (isTimeshift(ch.name) || isEmptyPpv(ch.name)) continue
                if (countryId != null && Countries.mentionsOtherCountry(ch.name, countryId, name)) continue
                collected.putIfAbsent(ch.url, ch)
            }
        }

        addAll(clearMatchesForQuery(idx, name, countryId))
        for (alias in aliasQueries(name, countryId)) {
            addAll(clearMatchesForQuery(idx, alias, countryId))
        }
        // Coincidencia por clave compacta dentro del mismo país ("Sportitalia" == "Sport Italia", "Supertennis" == "Super Tennis")
        if (collected.isEmpty()) {
            addAll(idx.compactMatches(name, countryId))
        }

        // Ordenar por calidad y estabilidad para el Fire TV (RAW/60fps/FHD/HEVC primero, SD/backup al final)
        return collected.values.sortedByDescending { ch -> Names.quality(ch.name, ch.group, wantUhd) }
    }

    private fun clearMatchesForQuery(idx: ChannelIndex, name: String, countryId: String?): List<Channel> {
        val want = Names.tokens(name)
        if (want.isEmpty()) return emptyList()
        val hasNumberOtherThanOne = want.any { it.all { c -> c.isDigit() } && it != "1" }

        val ranked = idx.rank(name, 120, strict = true, countryId = countryId)
        val out = ArrayList<Channel>()

        // 1. Coincidencias exactas (todas las palabras y lo que sobra es solo calidad/formato)
        for ((ch, _) in ranked) {
            val have = Names.tokens(ch.name)
            if (have.containsAll(want) && (have - want).all { it in VARIANT }) {
                out += ch
            }
        }

        // 2. Dial principal: si no pide un número >=2, "1" puede sobrar o faltar
        //    ("Movistar Liga de Campeones" <-> "M. LIGA DE CAMPEONES 1", "M. LaLiga" <-> "M.LALIGA 1", "ITV" <-> "ITV 1")
        if (!hasNumberOtherThanOne) {
            val core = want - "1"
            if (core.isNotEmpty()) {
                val pool = if ("1" in want) idx.rank(core.joinToString(" "), 120, strict = true, countryId = countryId) else ranked
                for ((ch, _) in pool) {
                    val have = Names.tokens(ch.name)
                    if (have.containsAll(core) && (have - core).all { it in VARIANT || it == "1" }) {
                        out += ch
                    }
                }
            }
        }
        return out
    }

    @Synchronized
    fun start(stations: () -> List<Station>) {
        if (running) return
        running = true; done = 0; total = 0; assigned = 0; error = null
        thread(name = "auto-asignar", isDaemon = true) {
            try {
                val app = App.instance
                val p = app.prefs
                if (app.playlist.isEmpty()) app.playlist.ensureLoaded(p.m3u)
                val idx = app.playlist.index()
                val todo = stations().filter { p.mappings(it.ref).isEmpty() }.distinctBy { it.ref }
                total = todo.size
                val batch = LinkedHashMap<String, List<Channel>>()
                for (st in todo) {
                    val m = clearMatches(idx, st.name, Stations.countryOf(st))
                    if (m.isNotEmpty()) { batch[st.ref] = m; assigned++ }
                    done++
                    if (batch.size >= 50) { p.setMappingsBulk(batch); batch.clear() }
                }
                p.setMappingsBulk(batch)
                if (assigned > 0) app.scheduleSyncPush()
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                running = false
            }
        }
    }
}
