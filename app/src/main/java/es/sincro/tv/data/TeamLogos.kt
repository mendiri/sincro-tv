package es.sincro.tv.data

import es.sincro.tv.Http
import es.sincro.tv.writeAtomic
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Índice persistente y ligero de escudos de equipos (fútbol europeo/español + NBA/NFL/NHL):
 * - Guarda caché en disco (`team_logos_v2.json`, ~20 KB) válida 24 h → 0 ms al abrir la app.
 * - Combina ESPN API pública (nombres multivariante + CDN redimensionado a 64×64 px, ~4 KB/escudo)
 *   con extracción regex ultrarrápida (<15 ms) de futbolenlatv.es para equipos españoles/copas.
 * - Cruce tolerante con alias español/inglés y limpieza de sufijos como `(F)`, `FC`, `CF`, `U21`.
 */
object TeamLogos {
    private const val FILE_NAME = "team_logos_v2.json"
    private const val TTL_MS = 24 * 3600_000L

    private val ESPN_LEAGUES = listOf(
        "soccer/esp.1",
        "soccer/esp.2",
        "soccer/eng.1",
        "soccer/eng.2",
        "soccer/ita.1",
        "soccer/ger.1",
        "soccer/fra.1",
        "soccer/por.1",
        "soccer/ned.1",
        "soccer/uefa.champions",
        "soccer/uefa.europa",
        "soccer/uefa.europa.conf",
        "basketball/nba",
        "football/nfl",
        "hockey/nhl",
    )

    private val ALIASES: Map<String, List<String>> = mapOf(
        "celta" to listOf("celta vigo", "celta de vigo", "rc celta"),
        "celta vigo" to listOf("celta", "rc celta"),
        "athletic club" to listOf("athletic bilbao", "athletic", "ath bilbao"),
        "athletic bilbao" to listOf("athletic club", "athletic"),
        "atletico madrid" to listOf("atletico de madrid", "atl madrid", "atleti"),
        "atletico de madrid" to listOf("atletico madrid", "atl madrid"),
        "real betis" to listOf("betis", "betis balompie"),
        "betis" to listOf("real betis"),
        "real sociedad" to listOf("sociedad", "r sociedad"),
        "espanyol" to listOf("espanol", "rcd espanyol"),
        "alaves" to listOf("deportivo alaves", "d alaves"),
        "rayo vallecano" to listOf("rayo"),
        "rayo" to listOf("rayo vallecano"),
        "barcelona" to listOf("fc barcelona", "barca"),
        "real madrid" to listOf("madrid"),
        "manchester city" to listOf("man city"),
        "man city" to listOf("manchester city"),
        "manchester united" to listOf("man utd", "man united"),
        "man utd" to listOf("manchester united"),
        "tottenham hotspur" to listOf("tottenham", "spurs"),
        "tottenham" to listOf("tottenham hotspur", "spurs"),
        "wolverhampton wanderers" to listOf("wolves", "wolverhampton"),
        "wolves" to listOf("wolverhampton wanderers", "wolverhampton"),
        "newcastle united" to listOf("newcastle"),
        "west ham united" to listOf("west ham"),
        "nottingham forest" to listOf("nottm forest", "nott forest"),
        "brighton & hove albion" to listOf("brighton", "brighton hove albion"),
        "inter" to listOf("inter milan", "internazionale", "fc internazionale"),
        "inter milan" to listOf("inter", "internazionale"),
        "ac milan" to listOf("milan"),
        "napoli" to listOf("napoles", "ssc napoli"),
        "napoles" to listOf("napoli"),
        "juventus" to listOf("juve"),
        "as roma" to listOf("roma"),
        "paris saint germain" to listOf("psg", "paris sg"),
        "psg" to listOf("paris saint germain", "paris sg"),
        "olympique marseille" to listOf("marseille", "marsella", "om"),
        "olympique lyonnais" to listOf("lyon", "olympique lyon"),
        "bayern munich" to listOf("bayern", "fc bayern", "bayern munchen"),
        "bayern" to listOf("bayern munich", "bayern munchen"),
        "borussia dortmund" to listOf("dortmund", "bvb"),
        "bayer leverkusen" to listOf("leverkusen"),
        "borussia monchengladbach" to listOf("gladbach", "monchengladbach", "b monchengladbach"),
        "eintracht frankfurt" to listOf("frankfurt"),
        "rb leipzig" to listOf("leipzig"),
        "koln" to listOf("cologne", "fc koln", "colonia"),
        "cologne" to listOf("koln", "colonia"),
        "sporting cp" to listOf("sporting", "sporting lisboa", "sporting lisbon"),
        "sporting" to listOf("sporting cp", "sporting lisboa"),
        "porto" to listOf("oporto", "fc porto"),
        "oporto" to listOf("porto", "fc porto"),
        "benfica" to listOf("sl benfica"),
        "ajax" to listOf("ajax amsterdam"),
        "psv" to listOf("psv eindhoven"),
        "feyenoord" to listOf("feyenoord rotterdam"),
    )

    @Volatile private var memMap: Map<String, String> = emptyMap()
    @Volatile private var memUpdatedAt: Long = 0L

    private fun cacheFile(dir: File) = File(dir, FILE_NAME)

    /** Carga instantánea desde RAM o disco (0 red). */
    fun loadCached(dir: File): Map<String, String> {
        if (memMap.isNotEmpty()) return memMap
        val f = cacheFile(dir)
        if (!f.exists()) return emptyMap()
        return runCatching {
            val root = JSONObject(f.readText())
            val ts = root.optLong("ts", 0L)
            val data = root.optJSONObject("logos") ?: return emptyMap()
            val out = LinkedHashMap<String, String>(data.length())
            val keys = data.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = data.optString(k)
                if (k.isNotBlank() && v.isNotBlank()) out[k] = v
            }
            if (out.isNotEmpty()) {
                memMap = out
                memUpdatedAt = ts
            }
            out
        }.getOrDefault(emptyMap())
    }

    fun isStale(dir: File): Boolean {
        if (memMap.isEmpty()) loadCached(dir)
        return memMap.isEmpty() || (System.currentTimeMillis() - memUpdatedAt) > TTL_MS
    }

    /** Refresca en paralelo desde ESPN + futbolenlatv.es (regex) y guarda en disco si la caché está vacía o caducada. */
    fun refreshIfStale(dir: File, force: Boolean = false): Map<String, String> {
        val current = loadCached(dir)
        if (!force && current.isNotEmpty() && (System.currentTimeMillis() - memUpdatedAt) <= TTL_MS) {
            return current
        }
        val merged = LinkedHashMap<String, String>(current)
        val fastClient = Http.client.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
        val pool = Executors.newFixedThreadPool(6)
        try {
            val tasks = ArrayList<Callable<Map<String, String>>>()
            for (league in ESPN_LEAGUES) {
                tasks += Callable { fetchEspnLeague(fastClient, league) }
            }
            tasks += Callable { fetchFutbolEnLaTvFast(fastClient) }
            val futures = tasks.map { pool.submit(it) }
            for (fut in futures) {
                val part = runCatching { fut.get(8, TimeUnit.SECONDS) }.getOrNull() ?: continue
                for ((k, v) in part) {
                    // ESPN (primeras tareas) tiene prioridad por su mayor resolución 64x64; futbolenlatv rellena el resto
                    merged.putIfAbsent(k, v)
                }
            }
        } finally {
            pool.shutdownNow()
        }
        if (merged.isNotEmpty()) {
            val now = System.currentTimeMillis()
            memMap = merged
            memUpdatedAt = now
            saveCache(dir, merged, now)
        }
        return memMap
    }

    private fun saveCache(dir: File, map: Map<String, String>, ts: Long) {
        runCatching {
            val logosObj = JSONObject()
            for ((k, v) in map) logosObj.put(k, v)
            val root = JSONObject().put("ts", ts).put("logos", logosObj)
            writeAtomic(cacheFile(dir), root.toString())
        }
    }

    internal fun toSmallEspnUrl(href: String): String {
        val s = href.trim()
        if (s.isBlank()) return ""
        val idx = s.indexOf("/i/teamlogos/")
        return if (s.startsWith("https://a.espncdn.com/i/teamlogos/", true) && idx >= 0) {
            "https://a.espncdn.com/combiner/i?img=${s.substring(idx)}&h=64&w=64"
        } else s
    }

    private fun fetchEspnLeague(client: okhttp3.OkHttpClient, leaguePath: String): Map<String, String> {
        val url = "https://site.api.espn.com/apis/site/v2/sports/$leaguePath/teams?limit=100"
        val body = try {
            val req = Request.Builder().url(url).header("User-Agent", Http.WEB_UA).build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return emptyMap()
                r.body?.string().orEmpty()
            }
        } catch (_: Exception) {
            return emptyMap()
        }
        return parseEspnTeamsJson(body)
    }

    fun parseEspnTeamsJson(jsonText: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        try {
            val root = JSONObject(jsonText)
            val sports = root.optJSONArray("sports") ?: return out
            for (s in 0 until sports.length()) {
                val leagues = sports.optJSONObject(s)?.optJSONArray("leagues") ?: continue
                for (l in 0 until leagues.length()) {
                    val teams = leagues.optJSONObject(l)?.optJSONArray("teams") ?: continue
                    for (t in 0 until teams.length()) {
                        val team = teams.optJSONObject(t)?.optJSONObject("team") ?: continue
                        val logos = team.optJSONArray("logos") ?: continue
                        var href = ""
                        for (i in 0 until logos.length()) {
                            val cand = logos.optJSONObject(i)?.optString("href").orEmpty()
                            if (cand.isNotBlank()) { href = toSmallEspnUrl(cand); break }
                        }
                        if (href.isBlank()) continue
                        val names = listOf(
                            team.optString("displayName"),
                            team.optString("shortDisplayName"),
                            team.optString("name"),
                            team.optString("location"),
                        )
                        for (nm in names) registerTeamKey(out, nm, href)
                    }
                }
            }
        } catch (_: Exception) { }
        return out
    }

    private val FTV_TD_RX = Regex("""<td class="(?:local|visitante)"[^>]*>([\s\S]{0,500}?)</td>""")
    private val FTV_ALT_RX = Regex("""alt-img="([^"]+)"""")
    private val FTV_SRC_RX = Regex("""\bsrc="([^"]+)"""")
    private val FTV_TITLE_RX = Regex("""\btitle="([^"]+)"""")
    private val TAG_RX = Regex("""<[^>]+>""")

    private fun fetchFutbolEnLaTvFast(client: okhttp3.OkHttpClient): Map<String, String> {
        val html = try {
            val req = Request.Builder().url("https://www.futbolenlatv.es/")
                .header("User-Agent", Http.WEB_UA)
                .header("Accept-Language", "es-ES,es;q=0.9")
                .build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return emptyMap()
                r.body?.string().orEmpty()
            }
        } catch (_: Exception) {
            return emptyMap()
        }
        return parseFutbolEnLaTvFast(html)
    }

    /** Extracción regex ultrarrápida (<15 ms) de escudos de equipos en futbolenlatv.es sin construir DOM Jsoup. */
    fun parseFutbolEnLaTvFast(html: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in FTV_TD_RX.findAll(html)) {
            val td = m.groupValues[1]
            val rawImg = (FTV_ALT_RX.find(td)?.groupValues?.get(1) ?: FTV_SRC_RX.find(td)?.groupValues?.get(1)).orEmpty().trim()
            if (rawImg.isBlank() || rawImg.startsWith("data:", true)) continue
            val img = when {
                rawImg.startsWith("http://", true) || rawImg.startsWith("https://", true) -> rawImg
                rawImg.startsWith("//") -> "https:$rawImg"
                rawImg.startsWith("/") -> "https://www.futbolenlatv.es$rawImg"
                else -> "https://www.futbolenlatv.es/$rawImg"
            }
            val titleName = FTV_TITLE_RX.find(td)?.groupValues?.get(1).orEmpty().trim()
            val textName = TAG_RX.replace(td, " ").replace(Regex("\\s+"), " ").trim()
            if (titleName.isNotBlank()) registerTeamKey(out, titleName, img)
            if (textName.isNotBlank()) registerTeamKey(out, textName, img)
        }
        return out
    }

    private fun cleanRawName(name: String): String = name
        .replace(Regex("""\s*\((?:F|W|M|Fem\.?|Women|B|II|U\d+)\)\s*""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("""\b(?:femenino|women|fem\.?|u\d{2}|sub-?\d{2})\b""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun registerTeamKey(out: MutableMap<String, String>, raw: String, url: String) {
        val cleaned = cleanRawName(raw)
        if (cleaned.length < 3) return
        val full = Names.normalize(cleaned)
        val key = Schedule.teamKey(cleaned)
        if (full.length >= 3) out.putIfAbsent(full, url)
        if (key.length >= 3) out.putIfAbsent(key, url)
    }

    /** Busca el escudo más preciso para un nombre de equipo usando normalización, alias y coincidencia parcial segura. */
    fun lookup(rawName: String, logos: Map<String, String>): String {
        if (rawName.isBlank() || logos.isEmpty()) return ""
        val cleaned = cleanRawName(rawName)
        if (cleaned.length < 2) return ""
        val full = Names.normalize(cleaned)
        val key = Schedule.teamKey(cleaned)

        logos[full]?.let { return it }
        logos[key]?.let { return it }

        // Alias conocidos español ↔ inglés / abreviaturas
        val aliasCandidates = (ALIASES[full].orEmpty() + ALIASES[key].orEmpty()).distinct()
        for (a in aliasCandidates) {
            logos[a]?.let { return it }
            logos[Schedule.teamKey(a)]?.let { return it }
        }

        // Coincidencia segura por primera palabra distintiva (ej. "Celta Vigo" -> "celta", "Real Sociedad B" -> "real sociedad")
        val words = key.split(' ').filter { it.length >= 4 }
        if (words.size >= 2) {
            val firstTwo = "${words[0]} ${words[1]}"
            logos[firstTwo]?.let { return it }
        }
        if (words.isNotEmpty() && words[0].length >= 5) {
            val w0 = words[0]
            if (w0 !in GENERIC_CITY_WORDS) {
                logos[w0]?.let { return it }
            }
        }
        return ""
    }

    private val GENERIC_CITY_WORDS = setOf(
        "united", "city", "sporting", "athletic", "atletico", "real", "inter", "olympique",
        "borussia", "racing", "deportivo", "union", "dynamo", "dinamo", "spartak", "lokomotiv",
        "central", "nacional", "independiente", "estudiantes", "santa", "san", "saint",
    )

    /** Enriquece cualquier lista de partidos (fútbol, baloncesto, NFL, NHL…) con escudos del catálogo [logos]. */
    fun enrich(matches: List<Match>, logos: Map<String, String>): List<Match> {
        if (logos.isEmpty()) return matches
        return matches.map { m ->
            if (m.away.isBlank()) return@map m
            val hl = m.homeLogo.ifBlank { lookup(m.home, logos) }
            val al = m.awayLogo.ifBlank { lookup(m.away, logos) }
            if (hl == m.homeLogo && al == m.awayLogo) m else m.copy(homeLogo = hl, awayLogo = al)
        }
    }
}
