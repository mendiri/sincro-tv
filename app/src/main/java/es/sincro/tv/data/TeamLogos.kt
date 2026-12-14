package es.sincro.tv.data

import es.sincro.tv.Http
import es.sincro.tv.writeAtomic
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Índice persistente, ligero y consciente del deporte para escudos de equipos:
 * - Caché en disco (`team_logos_v3.json`) separada en `general` (fútbol + NFL/NHL) y `basket`
 *   (Euroliga, EuroCup, ACB Liga Endesa y NBA) → evita cruces erróneos como Paris FC en baloncesto.
 * - Fuentes oficiales rápidas y ligeras:
 *   · `futbolenlatv.es` (regex <15 ms, prioritaria en el pool → Copa del Rey, 1ª/2ª RFEF, Liga F).
 *   · API oficial de Euroliga & EuroCup (`api-live.euroleague.net`, ~15 KB JSON).
 *   · Clubes oficiales de Liga Endesa (`acb.com/club`).
 *   · API pública ESPN (ligas europeas, copas nacionales incl. Copa del Rey, NBA, NFL, NHL, 64×64 px).
 * - Si una descarga queda incompleta (ej. al levantar WireGuard), la caché caduca en 60 s en lugar de 24 h
 *   para reintentarse automáticamente sin perder los escudos ya obtenidos.
 */
object TeamLogos {
    private const val FILE_NAME = "team_logos_v4.json"
    private const val TTL_COMPLETE_MS = 24 * 3600_000L
    private const val TTL_PARTIAL_MS = 60_000L

    data class Catalog(
        val general: Map<String, String> = emptyMap(),
        val basket: Map<String, String> = emptyMap(),
        val complete: Boolean = false,
    ) {
        val isEmpty get() = general.isEmpty() && basket.isEmpty()
        val isNotEmpty get() = !isEmpty
    }

    private val ESPN_GENERAL_LEAGUES = listOf(
        "soccer/esp.1" to 100,
        "soccer/esp.2" to 100,
        "soccer/esp.copa_del_rey" to 200,
        "soccer/eng.1" to 100,
        "soccer/eng.2" to 100,
        "soccer/eng.fa" to 200,
        "soccer/ita.1" to 100,
        "soccer/ita.coppa_italia" to 100,
        "soccer/ger.1" to 100,
        "soccer/ger.dfb_pokal" to 100,
        "soccer/fra.1" to 100,
        "soccer/fra.coupe_de_france" to 250,
        "soccer/por.1" to 100,
        "soccer/ned.1" to 100,
        "soccer/bel.1" to 100,
        "soccer/sco.1" to 100,
        "soccer/tur.1" to 100,
        "soccer/gre.1" to 100,
        "soccer/uefa.champions" to 100,
        "soccer/uefa.europa" to 100,
        "soccer/uefa.europa.conf" to 100,
        "football/nfl" to 100,
        "hockey/nhl" to 100,
    )

    private val ESPN_BASKET_LEAGUES = listOf(
        "basketball/nba" to 100,
    )

    private val GENERAL_ALIASES: Map<String, List<String>> = mapOf(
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
        "barca" to listOf("barcelona", "fc barcelona"),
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
        "olympiakos" to listOf("olympiacos", "olympiacos piraeus"),
        "olympiacos" to listOf("olympiakos", "olympiacos piraeus"),
        "panathinaikos" to listOf("panathinaikos athens", "pao"),
        "fenerbahce" to listOf("fenerbahce istanbul"),
        "besiktas" to listOf("besiktas istanbul"),
        "galatasaray" to listOf("galatasaray istanbul"),
        "crvena zvezda" to listOf("estrella roja", "red star", "red star belgrade"),
        "estrella roja" to listOf("crvena zvezda", "red star", "red star belgrade"),
    )

    private val BASKET_ALIASES: Map<String, List<String>> = mapOf(
        "olympiakos" to listOf("olympiacos", "olympiacos piraeus"),
        "olympiacos" to listOf("olympiakos", "olympiacos piraeus"),
        "panathinaikos" to listOf("panathinaikos aktor athens", "panathinaikos athens", "pao"),
        "fenerbahce" to listOf("fenerbahce beko", "fenerbahce ulker", "fenerbahce tarfin istanbul"),
        "anadolu efes" to listOf("efes", "anadolu efes istanbul"),
        "efes" to listOf("anadolu efes", "anadolu efes istanbul"),
        "crvena zvezda" to listOf("estrella roja", "red star", "crvena"),
        "estrella roja" to listOf("crvena zvezda", "red star", "crvena"),
        "red star" to listOf("crvena zvezda", "estrella roja"),
        "baskonia" to listOf("kosner baskonia", "saski baskonia", "baskonia vitoria gasteiz"),
        "valencia" to listOf("valencia basket", "valencia bc"),
        "valencia basket" to listOf("valencia", "valencia bc"),
        "virtus bologna" to listOf("virtus", "virtus segafredo bologna", "bologna"),
        "virtus" to listOf("virtus bologna"),
        "olimpia milano" to listOf("milan", "milano", "armani olimpia milan", "ea7 emporio armani milan"),
        "armani milan" to listOf("milan", "milano", "armani olimpia milan"),
        "milano" to listOf("milan", "armani olimpia milan"),
        "asvel" to listOf("ldlc asvel", "ldlc asvel villeurbanne", "asvel villeurbanne"),
        "maccabi" to listOf("maccabi tel aviv", "maccabi rapyd tel aviv", "maccabi playtika"),
        "maccabi tel aviv" to listOf("maccabi"),
        "partizan" to listOf("partizan belgrade", "partizan mozzart bet belgrade"),
        "zalgiris" to listOf("zalgiris kaunas"),
        "paris" to listOf("paris basketball"),
        "paris basketball" to listOf("paris"),
        "monaco" to listOf("as monaco", "as monaco basket"),
        "bayern" to listOf("bayern munich", "fc bayern munich"),
        "bayern munich" to listOf("bayern", "fc bayern munich"),
        "barcelona" to listOf("fc barcelona", "barca"),
        "barca" to listOf("fc barcelona", "barcelona"),
        "hapoel" to listOf("hapoel tel aviv", "hapoel tlv", "hapoel ibi tel aviv"),
        "hapoel tel aviv" to listOf("hapoel", "hapoel tlv"),
        "dubai" to listOf("dubai basketball"),
        "alba berlin" to listOf("alba"),
        "unicaja" to listOf("unicaja malaga"),
        "joventut" to listOf("joventut badalona", "asisa joventut"),
        "tenerife" to listOf("la laguna tenerife", "lenovo tenerife", "cb canarias"),
        "murcia" to listOf("ucam murcia"),
        "gran canaria" to listOf("dreamland gran canaria"),
        "bilbao" to listOf("surne bilbao", "bilbao basket"),
        "zaragoza" to listOf("casademont zaragoza"),
        "manresa" to listOf("kids us manresa", "baxi manresa"),
        "breogan" to listOf("rio breogan"),
        "andorra" to listOf("morabanc andorra"),
        "girona" to listOf("fiatc girona", "basquet girona"),
        "lleida" to listOf("ilerna lleida", "hiopos lleida"),
        "coruna" to listOf("leyma coruna"),
        "obradoiro" to listOf("monbus obradoiro"),
        "burgos" to listOf("san pablo burgos", "recoletas salud san pablo burgos"),
    )

    private val GENERIC_PREFIX_WORDS = setOf(
        "united", "city", "sporting", "athletic", "atletico", "real", "inter", "olympique",
        "borussia", "racing", "deportivo", "union", "dynamo", "dinamo", "spartak", "lokomotiv",
        "central", "nacional", "independiente", "estudiantes", "santa", "san", "saint",
        "basket", "basketball", "baloncesto", "club",
    )

    private val AMBIGUOUS_CITY_WORDS = setOf(
        "madrid", "paris", "london", "belgrade", "istanbul", "athens",
        "tel", "aviv", "bologna", "milan", "milano", "munich", "berlin", "roma", "manchester",
    )

    private val GENERIC_WORDS = GENERIC_PREFIX_WORDS + AMBIGUOUS_CITY_WORDS

    /** Equipos donde el nombre corto de fútbol NO debe usarse como reserva de baloncesto (ciudades con club distinto). */
    private val NO_FOOTBALL_FALLBACK_FOR_BASKET = setOf("paris", "london", "dubai", "milan", "milano", "bologna", "berlin")

    @Volatile private var memCatalog: Catalog = Catalog()
    @Volatile private var memUpdatedAt: Long = 0L

    private fun cacheFile(dir: File) = File(dir, FILE_NAME)

    /** Carga instantánea desde RAM o disco (0 red). */
    fun loadCached(dir: File): Catalog {
        if (memCatalog.isNotEmpty) return memCatalog
        val f = cacheFile(dir)
        if (!f.exists()) return Catalog()
        return runCatching {
            val root = JSONObject(f.readText())
            val ts = root.optLong("ts", 0L)
            val complete = root.optBoolean("complete", false)
            val general = readStringMap(root.optJSONObject("logos"))
            val basket = readStringMap(root.optJSONObject("basket"))
            val cat = Catalog(general = general, basket = basket, complete = complete)
            if (cat.isNotEmpty) {
                memCatalog = cat
                memUpdatedAt = ts
            }
            cat
        }.getOrDefault(Catalog())
    }

    private fun readStringMap(obj: JSONObject?): Map<String, String> {
        obj ?: return emptyMap()
        val out = LinkedHashMap<String, String>(obj.length())
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    fun isComplete(dir: File): Boolean {
        if (memCatalog.isEmpty) loadCached(dir)
        return memCatalog.complete
    }

    fun isStale(dir: File): Boolean {
        if (memCatalog.isEmpty) loadCached(dir)
        if (memCatalog.isEmpty) return true
        val ttl = if (memCatalog.complete) TTL_COMPLETE_MS else TTL_PARTIAL_MS
        return (System.currentTimeMillis() - memUpdatedAt) > ttl
    }

    /**
     * Refresca en paralelo dando prioridad máxima a futbolenlatv.es + Euroliga + EuroCup + ACB
     * para que terminen en ~1 s (antes de que se levante WireGuard), junto con ESPN.
     */
    fun refreshIfStale(dir: File, force: Boolean = false): Catalog {
        val current = loadCached(dir)
        val ttl = if (current.complete) TTL_COMPLETE_MS else TTL_PARTIAL_MS
        if (!force && current.isNotEmpty && (System.currentTimeMillis() - memUpdatedAt) <= ttl) {
            return current
        }
        val mergedGeneral = LinkedHashMap<String, String>(current.general)
        val mergedBasket = LinkedHashMap<String, String>(current.basket)

        val fastClient = Http.client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        val pool = Executors.newFixedThreadPool(8)
        var ftvOk = false
        var euroleagueOk = false
        var espnOkCount = 0
        try {
            // 1) Tareas prioritarias: arrancan en t=0 (13 KB Euroliga, 20 KB EuroCup, ACB, futbolenlatv)
            val euroFut = pool.submit(Callable { fetchEuroleagueCompetition(fastClient, "E") })
            val eurocupFut = pool.submit(Callable { fetchEuroleagueCompetition(fastClient, "U") })
            val acbFut = pool.submit(Callable { fetchAcbClubs(fastClient) })
            val ftvFut = pool.submit(Callable { fetchFutbolEnLaTvFast(fastClient) })

            val basketEspnFuts = ESPN_BASKET_LEAGUES.map { (lg, lim) ->
                pool.submit(Callable { fetchEspnLeague(fastClient, lg, lim) })
            }
            val generalEspnFuts = ESPN_GENERAL_LEAGUES.map { (lg, lim) ->
                pool.submit(Callable { fetchEspnLeague(fastClient, lg, lim) })
            }

            // Recoge baloncesto (Euroliga > EuroCup > ACB > NBA ESPN)
            val euroPart = runCatching { euroFut.get(12, TimeUnit.SECONDS) }.getOrDefault(emptyMap())
            if (euroPart.isNotEmpty()) {
                euroleagueOk = true
                for ((k, v) in euroPart) mergedBasket[k] = v
            }
            val eurocupPart = runCatching { eurocupFut.get(12, TimeUnit.SECONDS) }.getOrDefault(emptyMap())
            for ((k, v) in eurocupPart) mergedBasket.putIfAbsent(k, v)

            val acbPart = runCatching { acbFut.get(12, TimeUnit.SECONDS) }.getOrDefault(emptyMap())
            for ((k, v) in acbPart) mergedBasket.putIfAbsent(k, v)

            for (fut in basketEspnFuts) {
                val part = runCatching { fut.get(10, TimeUnit.SECONDS) }.getOrDefault(emptyMap())
                if (part.isNotEmpty()) espnOkCount++
                for ((k, v) in part) mergedBasket.putIfAbsent(k, v)
            }

            // Recoge fútbol/general: ESPN primero por su 64×64 limpio, luego futbolenlatv rellena Copa del Rey / RFEF
            for (fut in generalEspnFuts) {
                val part = runCatching { fut.get(10, TimeUnit.SECONDS) }.getOrDefault(emptyMap())
                if (part.isNotEmpty()) espnOkCount++
                for ((k, v) in part) mergedGeneral.putIfAbsent(k, v)
            }
            val ftvPart = runCatching { ftvFut.get(12, TimeUnit.SECONDS) }.getOrDefault(emptyMap())
            if (ftvPart.isNotEmpty()) {
                ftvOk = true
                for ((k, v) in ftvPart) mergedGeneral.putIfAbsent(k, v)
            }
        } finally {
            pool.shutdownNow()
        }

        val complete = (espnOkCount >= 12 && ftvOk && euroleagueOk) || (current.complete && mergedGeneral.size >= current.general.size && mergedBasket.size >= current.basket.size)
        val result = Catalog(general = mergedGeneral, basket = mergedBasket, complete = complete)
        if (result.isNotEmpty) {
            val now = System.currentTimeMillis()
            memCatalog = result
            memUpdatedAt = now
            saveCache(dir, result, now)
        }
        return memCatalog
    }

    private fun saveCache(dir: File, cat: Catalog, ts: Long) {
        runCatching {
            val logosObj = JSONObject()
            for ((k, v) in cat.general) logosObj.put(k, v)
            val basketObj = JSONObject()
            for ((k, v) in cat.basket) basketObj.put(k, v)
            val root = JSONObject()
                .put("ts", ts)
                .put("complete", cat.complete)
                .put("logos", logosObj)
                .put("basket", basketObj)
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

    private fun fetchEspnLeague(client: OkHttpClient, leaguePath: String, limit: Int = 100): Map<String, String> {
        val url = "https://site.api.espn.com/apis/site/v2/sports/$leaguePath/teams?limit=$limit"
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

    /** Temporada activa de Euroliga/EuroCup (ej. oct 2026 → 2026; mar 2027 → 2026). */
    private fun currentEuroleagueSeasonYear(): Int {
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) // 0-based: Agosto = 7
        return if (month >= Calendar.AUGUST) year else year - 1
    }

    private fun fetchEuroleagueCompetition(client: OkHttpClient, compCode: String): Map<String, String> {
        val baseYear = currentEuroleagueSeasonYear()
        for (yr in listOf(baseYear, baseYear - 1)) {
            val url = "https://api-live.euroleague.net/v2/competitions/$compCode/seasons/$compCode$yr/clubs"
            val body = try {
                val req = Request.Builder().url(url).header("User-Agent", Http.WEB_UA).build()
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) "" else r.body?.string().orEmpty()
                }
            } catch (_: Exception) { "" }
            if (body.isNotBlank()) {
                val parsed = parseEuroleagueClubsJson(body)
                if (parsed.isNotEmpty()) return parsed
            }
        }
        return emptyMap()
    }

    /** Parsea clubes de `api-live.euroleague.net/v2/competitions/.../clubs` (Euroliga y EuroCup). */
    fun parseEuroleagueClubsJson(jsonText: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        try {
            val root = JSONObject(jsonText)
            val data = root.optJSONArray("data") ?: return out
            for (i in 0 until data.length()) {
                val club = data.optJSONObject(i) ?: continue
                val crest = club.optJSONObject("images")?.optString("crest").orEmpty().trim()
                if (crest.isBlank() || !crest.startsWith("http", true)) continue
                val names = listOf(
                    club.optString("name"),
                    club.optString("abbreviatedName"),
                    club.optString("editorialName"),
                )
                for (nm in names) registerTeamKey(out, nm, crest, allowCityExact = true)
            }
        } catch (_: Exception) { }
        return out
    }

    private val ACB_CLUB_RX = Regex("""<img[^>]+alt="([^"]+?) logo"[^>]+src="(https://static\.acb\.com/[^"]+)"""")

    private fun fetchAcbClubs(client: OkHttpClient): Map<String, String> {
        val html = try {
            val req = Request.Builder().url("https://www.acb.com/club")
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
        return parseAcbClubsHtml(html)
    }

    /** Extrae los 18 clubes de Liga Endesa desde `acb.com/club` (registra nombre completo y ciudad/club sin patrocinador). */
    fun parseAcbClubsHtml(html: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in ACB_CLUB_RX.findAll(html)) {
            val rawName = decodeEntities(m.groupValues[1]).trim()
            val img = m.groupValues[2].trim()
            if (rawName.isBlank() || img.isBlank()) continue
            registerTeamKey(out, rawName, img)
            // Muchos clubes ACB tienen formato "Patrocinador Ciudad" (ej. "Asisa Joventut", "Kosner Baskonia", "Casademont Zaragoza")
            val words = Schedule.teamKey(rawName).split(' ').filter { it.isNotBlank() }
            if (words.size >= 2) {
                val last = words.last()
                if (last.length >= 5 && last !in GENERIC_WORDS) {
                    out.putIfAbsent(last, img)
                }
            }
        }
        return out
    }

    private val FTV_TD_RX = Regex("""<td class="(?:local|visitante)"[^>]*>([\s\S]{0,600}?)</td>""")
    private val FTV_ALT_RX = Regex("""alt-img="([^"]+)"""")
    private val FTV_SRC_RX = Regex("""\bsrc="([^"]+)"""")
    private val FTV_TITLE_RX = Regex("""\btitle="([^"]+)"""")
    private val TAG_RX = Regex("""<[^>]+>""")

    private fun fetchFutbolEnLaTvFast(client: OkHttpClient): Map<String, String> {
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
            val titleName = decodeEntities(FTV_TITLE_RX.find(td)?.groupValues?.get(1).orEmpty()).trim()
            val textName = decodeEntities(TAG_RX.replace(td, " ").replace(Regex("\\s+"), " ")).trim()
            if (titleName.isNotBlank()) registerTeamKey(out, titleName, img)
            if (textName.isNotBlank()) registerTeamKey(out, textName, img)
        }
        return out
    }

    private fun decodeEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")

    private fun cleanRawName(name: String): String = name
        .replace(Regex("""\s*\((?:F|W|M|Fem\.?|Women|B|II|U\d+)\)\s*""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("""\b(?:femenino|women|fem\.?|u\d{2}|sub-?\d{2})\b""", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private val CLUB_PREFIX_STRIP = setOf(
        "real", "deportivo", "sporting", "racing", "recreativo", "cultural",
        "gimnastic", "gimnastica", "olympique", "borussia", "eintracht",
        "dynamo", "dinamo", "spartak", "lokomotiv", "stade", "atletico",
    )

    private fun registerTeamKey(
        out: MutableMap<String, String>,
        raw: String,
        url: String,
        allowCityExact: Boolean = false,
    ) {
        val cleaned = cleanRawName(raw)
        if (cleaned.length < 3) return
        val full = Names.normalize(cleaned)
        val key = Schedule.teamKey(cleaned)
        val blocked = if (allowCityExact) GENERIC_PREFIX_WORDS else GENERIC_WORDS
        if (full.length >= 3 && full !in blocked) {
            out.putIfAbsent(full, url)
        }
        if (key.length >= 3 && key !in blocked) {
            out.putIfAbsent(key, url)
        }
        // Si el club empieza por un prefijo clásico ("Real Zaragoza", "Real Oviedo", "Deportivo Alavés", "Borussia Dortmund"),
        // registra también el nombre corto ("zaragoza", "oviedo", "alaves", "dortmund") salvo ciudades ambiguas ("madrid", "paris"…).
        val parts = key.split(' ').filter { it.isNotBlank() }
        if (parts.size >= 2 && parts[0] in CLUB_PREFIX_STRIP) {
            val rest = parts.drop(1).joinToString(" ")
            if (rest.length >= 5 && rest !in GENERIC_WORDS) {
                out.putIfAbsent(rest, url)
            }
        }
    }

    /** Busca el escudo más preciso en [logos] usando normalización, alias y coincidencia parcial segura. */
    fun lookup(
        rawName: String,
        logos: Map<String, String>,
        aliases: Map<String, List<String>> = GENERAL_ALIASES,
    ): String {
        if (rawName.isBlank() || logos.isEmpty()) return ""
        val cleaned = cleanRawName(rawName)
        if (cleaned.length < 2) return ""
        val full = Names.normalize(cleaned)
        val key = Schedule.teamKey(cleaned)

        logos[full]?.let { return it }
        logos[key]?.let { return it }

        val aliasCandidates = (aliases[full].orEmpty() + aliases[key].orEmpty()).distinct()
        for (a in aliasCandidates) {
            logos[a]?.let { return it }
            logos[Schedule.teamKey(a)]?.let { return it }
        }

        val words = key.split(' ').filter { it.length >= 4 }
        if (words.size >= 2) {
            val firstTwo = "${words[0]} ${words[1]}"
            logos[firstTwo]?.let { return it }
            val lastTwo = "${words[words.size - 2]} ${words.last()}"
            logos[lastTwo]?.let { return it }
        }
        if (words.isNotEmpty() && words[0].length >= 5) {
            val w0 = words[0]
            if (w0 !in GENERIC_WORDS) {
                logos[w0]?.let { return it }
            }
        }
        if (words.size >= 2 && words.last().length >= 5) {
            val wLast = words.last()
            if (wLast !in GENERIC_WORDS) {
                logos[wLast]?.let { return it }
            }
        }
        return ""
    }

    /** Búsqueda consciente del deporte: los partidos de baloncesto consultan primero Euroliga/EuroCup/ACB/NBA. */
    fun lookupForSport(rawName: String, sport: String, catalog: Catalog): String {
        if (rawName.isBlank() || catalog.isEmpty) return ""
        val isBasket = Follow.sportKey(sport) == "baloncesto"
        if (isBasket) {
            val hit = lookup(rawName, catalog.basket, BASKET_ALIASES)
            if (hit.isNotBlank()) return hit
            val norm = Schedule.teamKey(cleanRawName(rawName))
            if (norm in NO_FOOTBALL_FALLBACK_FOR_BASKET) return ""
            return lookup(rawName, catalog.general, GENERAL_ALIASES)
        }
        return lookup(rawName, catalog.general, GENERAL_ALIASES)
    }

    /** Enriquece cualquier lista de partidos con el catálogo [catalog] respetando el deporte de cada evento. */
    fun enrich(matches: List<Match>, catalog: Catalog, replaceExisting: Boolean = false): List<Match> {
        if (catalog.isEmpty) return matches
        return matches.map { m ->
            if (m.away.isBlank()) return@map m
            val hl = if (replaceExisting || m.homeLogo.isBlank()) {
                lookupForSport(m.home, m.sport, catalog).ifBlank { m.homeLogo }
            } else m.homeLogo
            val al = if (replaceExisting || m.awayLogo.isBlank()) {
                lookupForSport(m.away, m.sport, catalog).ifBlank { m.awayLogo }
            } else m.awayLogo
            if (hl == m.homeLogo && al == m.awayLogo) m else m.copy(homeLogo = hl, awayLogo = al)
        }
    }

    /** Sobrecarga de compatibilidad para mapas planos (tests / utilidades). */
    fun enrich(matches: List<Match>, logos: Map<String, String>): List<Match> =
        enrich(matches, Catalog(general = logos))
}
