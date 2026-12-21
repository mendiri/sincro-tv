package es.sincro.tv.data

import es.sincro.tv.App
import es.sincro.tv.Clock
import es.sincro.tv.Http
import es.sincro.tv.net.Net
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Programación de Live Guide (sport-tv-guide.live), con hora de Madrid.
 * Mejoras v2.0:
 * - Reintento individual de páginas fallidas (no aborta el día entero por un timeout puntual).
 * - Deduplicación agrupada por (fecha, hora) con textos pre-normalizados (mucho más rápida).
 */
object LiveGuide {
    private const val BASE = "https://sport-tv-guide.live"
    private const val SPAIN = "16"
    private const val ENGLISH_MARK = "|en"

    @Volatile var debug: ((String) -> Unit)? = null

    val COUNTRIES = listOf(
        "16" to "España", "2" to "Reino Unido", "19" to "Portugal", "17" to "Italia", "4" to "Alemania", "18" to "Francia",
        "10" to "Países Bajos", "33" to "Bélgica", "6" to "Suiza", "5" to "Austria", "15" to "Irlanda", "76" to "Luxemburgo",
        "21" to "Suecia", "22" to "Noruega", "28" to "Dinamarca", "20" to "Finlandia", "72" to "Islandia",
        "30" to "Polonia", "31" to "Rep. Checa", "32" to "Eslovaquia", "34" to "Hungría", "42" to "Rumanía", "50" to "Bulgaria",
        "24" to "Croacia", "23" to "Eslovenia", "25" to "Serbia", "38" to "Bosnia", "36" to "Albania", "26" to "Grecia",
        "27" to "Chipre", "73" to "Malta", "35" to "Turquía", "37" to "Rusia", "41" to "Ucrania", "47" to "Bielorrusia",
        "46" to "Estonia", "40" to "Letonia", "45" to "Lituania", "74" to "Georgia", "59" to "Azerbaiyán", "71" to "Kazajistán",
        "1" to "EE. UU.", "7" to "Canadá", "44" to "México", "75" to "Rep. Dominicana", "67" to "Guatemala", "69" to "El Salvador",
        "68" to "Honduras", "81" to "Nicaragua", "79" to "Costa Rica", "83" to "Panamá", "62" to "Colombia", "65" to "Venezuela",
        "80" to "Ecuador", "63" to "Perú", "78" to "Bolivia", "64" to "Chile", "61" to "Argentina", "66" to "Paraguay",
        "82" to "Uruguay", "60" to "Brasil",
        "58" to "Marruecos", "85" to "Egipto", "43" to "Nigeria", "57" to "Kenia", "14" to "Sudáfrica",
        "48" to "Israel", "39" to "Catar", "12" to "Arabia Saudí", "70" to "Pakistán", "9" to "India",
        "84" to "China", "52" to "Hong Kong", "56" to "Macao", "54" to "Taiwán", "77" to "Japón", "53" to "Tailandia",
        "55" to "Vietnam", "13" to "Myanmar", "11" to "Malasia", "8" to "Singapur", "51" to "Indonesia", "49" to "Filipinas",
        "3" to "Australia", "29" to "Nueva Zelanda",
        "101" to "Streams Europa", "102" to "Streams mundo",
    )

    val ALL_COUNTRIES = COUNTRIES.joinToString(",") { it.first }
    private val MADRID = TimeZone.getTimeZone("Europe/Madrid")

    /** Cookies obligatorias que sport-tv-guide.live no debe sobrescribir (fija idioma español lang=3 y zona horaria local aunque la VPN esté en otro país). */
    fun buildPinnedCookies(countries: List<String>, tz: TimeZone = Clock.localZone()): Map<String, String> {
        val tzId = tz.id.takeIf { it.isNotBlank() && it != "GMT" && it != "UTC" } ?: "Europe/Madrid"
        return linkedMapOf(
            "mycountries" to java.net.URLEncoder.encode(countries.joinToString(","), "UTF-8"),
            "user_time_zone" to java.net.URLEncoder.encode(tzId, "UTF-8"),
            "user_time_zone_id" to "1",
            "time_format_12" to "0",
            "lang" to "3",
            "loc_lang" to "3",
        )
    }

    private class Jar : CookieJar {
        val cookies = LinkedHashMap<String, Cookie>()
        val pinned = HashSet<String>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) if (c.name !in pinned) this.cookies[c.name] = c
        }
        override fun loadForRequest(url: HttpUrl) = cookies.values.toList()
    }

    fun fetch(): List<Match> {
        val p = App.instance.prefs
        val res = fetch(p.countries.split(',').map { it.trim() }.filter { it.isNotBlank() })
        p.knownSports = (p.knownSports.split(',') + res.map { it.sport })
            .map { it.trim() }.filter { it.isNotBlank() }
            .map { normalizeSportName(it) }
            .distinct().sorted().joinToString(",")
        return res
    }

    fun fetch(countries: List<String>): List<Match> {
        val want = countries.ifEmpty { listOf(SPAIN) }
        if (!Clock.known) {
            runCatching {
                Net.webClient(connectTimeoutSec = 5L, readTimeoutSec = 8L)
                    .newCall(Request.Builder().url(BASE).head().header("User-Agent", Http.WEB_UA).build())
                    .execute().close()
            }
        }
        val tz = Clock.localZone()
        val now = Clock.local()
        val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
        val es = SimpleDateFormat("dd/MM/yyyy", Locale.US).apply { timeZone = tz }
        val tomorrow = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
        val pages = Executors.newFixedThreadPool(6)
        val days = Executors.newFixedThreadPool(2)
        try {
            val today = days.submit<List<Match>> { day(want, es.format(now.time), null, tz, pages) }
            val next = days.submit<List<Match>> { day(want, es.format(tomorrow.time), iso.format(tomorrow.time), tz, pages) }
            val out = today.get() + runCatching { next.get() }.getOrDefault(emptyList())
            if (out.isEmpty()) throw IOException("No he podido leer la programación de Live Guide (puede que la web haya cambiado)")
            return Schedule.upcoming(out, now)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Exception) ?: e
        } finally {
            pages.shutdownNow()
            days.shutdownNow()
        }
    }

    private fun day(
        countries: List<String>,
        date: String,
        isoDate: String?,
        tz: TimeZone,
        pool: java.util.concurrent.ExecutorService,
    ): List<Match> {
        val jar = Jar()
        val host = "sport-tv-guide.live"
        fun ck(n: String, v: String) = Cookie.Builder().domain(host).path("/").name(n).value(v).build()
        for ((k, v) in buildPinnedCookies(countries, tz)) {
            jar.cookies[k] = ck(k, v)
            jar.pinned += k
        }
        val client = Net.webClient(connectTimeoutSec = 7L, readTimeoutSec = 20L).newBuilder().cookieJar(jar).build()

        fun get(path: String): String = client.newCall(
            Request.Builder().url(BASE + path)
                .header("User-Agent", Http.WEB_UA)
                .header("Accept-Language", "es-ES,es;q=0.9")
                .build(),
        ).execute().use {
            if (!it.isSuccessful) throw IOException("Live Guide respondió con error ${it.code}")
            it.body!!.string()
        }

        fun post(path: String, vararg kv: Pair<String, String>): String {
            val body = FormBody.Builder().apply { kv.forEach { (k, v) -> add(k, v) } }.build()
            return client.newCall(
                Request.Builder().url(BASE + path).post(body)
                    .header("User-Agent", Http.WEB_UA)
                    .header("Accept-Language", "es-ES,es;q=0.9")
                    .header("Referer", "$BASE/es")
                    .header("Origin", BASE)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .build(),
            ).execute().use { it.body?.string().orEmpty() }
        }

        var first = get("/es")
        if (isoDate != null) {
            if (post("/ajaxdata/selectdate", "d" to isoDate).trim() != "ok") return emptyList()
            first = get("/es")
        }

        val seen = HashSet<String>()
        val englishFormat = HashSet<Match>()
        val events = ArrayList<Match>()
        val programs = ArrayList<Match>()
        fun add(html: String) {
            for ((k, m) in parseKeyed(html, date)) if (seen.add(k)) {
                if (k.startsWith("/")) events += m else programs += m
                if (k.contains(ENGLISH_MARK)) englishFormat += m
            }
        }
        add(first)

        var p = 1
        var done = false
        var consecutiveErrors = 0
        while (!done && p <= 30) {
            val batch = (p until p + 5).map { n ->
                pool.submit<JSONObject?> {
                    for (attempt in 0..1) {
                        val raw = try {
                            post("/ajaxdata/nextlistpage", "l" to "0", "p" to n.toString(), "c" to "-1", "t" to "99", "d" to "", "x" to "0")
                        } catch (e: Exception) {
                            debug?.invoke("p$n intento $attempt error: ${e.message}")
                            null
                        }
                        if (!raw.isNullOrBlank()) {
                            val parsed = runCatching { JSONObject(raw) }.getOrNull()
                            if (parsed != null) return@submit parsed
                        }
                    }
                    null
                }
            }
            for (f in batch) {
                val j = f.get()
                if (j == null) {
                    consecutiveErrors++
                    if (consecutiveErrors >= 2) { done = true; break }
                    continue
                }
                consecutiveErrors = 0
                add(j.optString("data"))
                if (j.optBoolean("last", true)) { done = true; break }
            }
            p += 5
        }
        val d = dedupeRanked(events.map { it to (if (it in englishFormat) 1 else 0) } + programs.map { it to 2 })
        debug?.invoke("día $date: ${events.size} eventos + ${programs.size} de parrilla -> ${d.size}")
        // Si la paginación AJAX falló por bloqueo de IP de VPN y apenas devolvió la cabecera del día, avisa para activar el respaldo
        if (isoDate == null && consecutiveErrors >= 2 && d.size < 15) {
            throw IOException("Live Guide bloqueó la paginación desde esta VPN (solo ${d.size} eventos)")
        }
        return d
    }

    fun dedupe(list: List<Match>): List<Match> = dedupeRanked(list.map { it to 0 })

    private class NormMatch(
        val match: Match,
        val refs: Set<String>,
        val homeNorm: String,
        val awayNorm: String,
        val fullNorm: String,
    )

    private fun sameChannels(a: NormMatch, b: NormMatch): Boolean {
        val common = a.refs.intersect(b.refs).size
        return common >= 2 && common >= 0.6 * minOf(a.refs.size, b.refs.size)
    }

    private fun sameTeams(k: NormMatch, m: NormMatch): Boolean {
        if (k.homeNorm.length < 3 || !m.fullNorm.contains(k.homeNorm)) return false
        return k.awayNorm.isBlank() || m.fullNorm.contains(k.awayNorm)
    }

    /** Deduplicación agrupada por (fecha, hora) para evitar comparaciones cuadráticas innecesarias. */
    fun dedupeRanked(list: List<Pair<Match, Int>>): List<Match> {
        val buckets = HashMap<String, MutableList<NormMatch>>()
        val kept = ArrayList<Match>(list.size)
        val sorted = list.sortedWith(compareBy({ it.second }, { it.first.title.length + it.first.competition.length }))
        for ((m, _) in sorted) {
            val nm = NormMatch(
                m,
                m.refs.toSet(),
                Names.normalize(m.home),
                Names.normalize(m.away),
                Names.normalize(m.title + " " + m.competition),
            )
            val key = "${m.date}|${m.time}"
            val bucket = buckets.getOrPut(key) { ArrayList(4) }
            val dup = bucket.any { k -> sameChannels(k, nm) || sameTeams(k, nm) }
            if (!dup) {
                bucket += nm
                kept += m
            }
        }
        return kept.sortedWith(compareBy({ it.date }, { it.time }))
    }

    fun parse(html: String, date: String): List<Match> = parseKeyed(html, date).map { it.second }

    private fun splitEventTitle(event: String): Pair<List<String>, Boolean> {
        val atMatch = Regex("^(.+?) at (.+)$").find(event)
        val vsMatch = Regex("^(.+?) (?:vs\\.?|v) (.+)$", RegexOption.IGNORE_CASE).find(event)
        val english = !event.contains(" - ") && (atMatch != null || vsMatch != null)
        val parts = when {
            event.contains(" - ") -> event.split(" - ", limit = 2)
            atMatch != null -> listOf(atMatch.groupValues[2], atMatch.groupValues[1])
            vsMatch != null -> listOf(vsMatch.groupValues[1], vsMatch.groupValues[2])
            else -> listOf(event)
        }
        return parts to english
    }

    private fun isoToEsDate(iso: String): String? {
        val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})").find(iso.trim()) ?: return null
        return "${m.groupValues[3]}/${m.groupValues[2]}/${m.groupValues[1]}"
    }

    private fun parseKeyed(html: String, date: String): List<Pair<String, Match>> {
        val doc = Jsoup.parse(html)
        val out = ArrayList<Pair<String, Match>>()
        for (a in doc.select(".article")) {
            val time = to24h(a.selectFirst("b")?.text().orEmpty()) ?: continue
            val sport = a.selectFirst("img[data-src~=/images/t\\d+\\.png], img[src~=/images/t\\d+\\.png]")?.attr("title").orEmpty()
            val lines = a.select("div.col-inline div.text-nowrap").map { it.text().trim() }
                .ifEmpty { a.select("div.text-nowrap").filter { it.select("div.text-nowrap").size == 1 }.map { it.text().trim() }.distinct() }
            val event = lines.getOrNull(0).orEmpty()
            val league = lines.getOrNull(1).orEmpty()
            if (event.isBlank()) continue
            val stations = a.select("img[src*=tvm-station], img[data-src*=tvm-station]").map { img ->
                val src = img.attr("data-src").ifBlank { img.attr("src") }
                img.attr("title").replace("[]", "").trim() to (Regex("-(\\d+)\\.png").find(src)?.groupValues?.get(1) ?: "")
            }.filter { it.first.isNotBlank() }.distinctBy { refOf(it.first, it.second) }
            val (parts, english) = splitEventTitle(event)
            val rawHref = a.attr("href").trim()
            val eventUrl = if (rawHref.startsWith("/")) rawHref else ""
            val key = rawHref.ifBlank { a.attr("data-id") } + "|" + time + "|" + event + (if (english) ENGLISH_MARK else "")
            out += key to Match(
                date,
                time,
                league,
                parts[0].trim(),
                parts.getOrNull(1)?.trim().orEmpty(),
                stations.map { it.first },
                normalizeSportName(sport),
                stations.map { it.second },
                eventUrl = eventUrl,
            )
        }
        // Nuevo formato de portada (/es): tarjetas .stg-match dentro de section.stg-schedule-group
        for (card in doc.select("div.stg-match")) {
            val timeEl = card.selectFirst(".stg-match-time time")
            val dtAttr = timeEl?.attr("datetime").orEmpty()
            val time = to24h(timeEl?.text().orEmpty().ifBlank { card.selectFirst(".stg-match-time")?.text().orEmpty() })
                ?: Regex("T(\\d{2}:\\d{2})").find(dtAttr)?.groupValues?.get(1)
                ?: continue
            val matchDate = isoToEsDate(dtAttr)
                ?: card.parents().firstOrNull { it.hasClass("stg-schedule-group") }?.attr("data-day")?.let { isoToEsDate(it) }
                ?: date
            val link = card.selectFirst("a.stg-match-event-link")
            val event = link?.text()?.trim().orEmpty().ifBlank { card.selectFirst(".stg-match-title-row")?.text()?.trim().orEmpty() }
            if (event.isBlank()) continue
            val sport = card.selectFirst(".stg-match-sport")?.text()?.trim().orEmpty()
            val league = card.selectFirst(".stg-match-competition")?.text()?.trim().orEmpty()
                .ifBlank { card.attr("data-league").trim() }
            val leagueLogo = card.selectFirst("img.stg-match-league-logo")?.let { img ->
                val src = img.attr("src").ifBlank { img.attr("data-src") }.trim()
                when {
                    src.startsWith("http://", true) || src.startsWith("https://", true) -> src
                    src.startsWith("//") -> "https:$src"
                    src.startsWith("/") -> "$BASE$src"
                    else -> ""
                }
            }.orEmpty()
            val stations = card.select(".stg-match-stations .stg-station").mapNotNull { st ->
                val rawTitle = st.attr("title").ifBlank { st.selectFirst("img")?.attr("alt").orEmpty() }
                val cleanName = rawTitle.substringBefore("·").replace("[]", "").trim()
                if (cleanName.isBlank()) return@mapNotNull null
                val src = st.selectFirst("source")?.attr("srcset").orEmpty()
                    .ifBlank { st.selectFirst("img")?.attr("src").orEmpty() }
                val id = Regex("-(\\d+)\\.png").find(src)?.groupValues?.get(1) ?: ""
                cleanName to id
            }.distinctBy { refOf(it.first, it.second) }
            val (parts, english) = splitEventTitle(event)
            val rawHref = link?.attr("href").orEmpty().trim()
            val eventUrl = if (rawHref.startsWith("/")) rawHref else ""
            val href = rawHref.ifBlank { "/stg" }
            val key = "$href|$time|$event" + (if (english) ENGLISH_MARK else "")
            out += key to Match(
                matchDate,
                time,
                league,
                parts[0].trim(),
                parts.getOrNull(1)?.trim().orEmpty(),
                stations.map { it.first },
                normalizeSportName(sport),
                stations.map { it.second },
                leagueLogo = leagueLogo,
                eventUrl = eventUrl,
            )
        }
        return out
    }

    /** Emisora obtenida de la ficha mundial completa de un evento (`/es/event/...`). */
    data class EventStation(
        val name: String,
        val countryTag: String = "",
        val countryId: String? = null,
        val id: String = "",
    ) {
        val displayName: String get() = if (countryTag.isNotBlank()) "$name [$countryTag]" else name
    }

    private const val EVENT_CACHE_TTL_MS = 15 * 60_000L
    private val eventStationsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<EventStation>>>()
    private val TAG_SUFFIX_RX = Regex("""\s*\[([^\]]+)\]\s*$""")

    fun cachedEventStations(eventUrl: String): List<EventStation>? {
        if (eventUrl.isBlank()) return null
        val entry = eventStationsCache[eventUrl] ?: return null
        return if (System.currentTimeMillis() - entry.first <= EVENT_CACHE_TTL_MS) entry.second else null
    }

    /** Descarga bajo demanda (<0,5 s) TODOS los canales de todos los países que emiten un evento en Live Guide. */
    fun fetchEventStations(eventUrl: String): List<EventStation> {
        val path = eventUrl.trim()
        if (path.isBlank() || !path.startsWith("/")) return emptyList()
        cachedEventStations(path)?.let { return it }
        val url = BASE + path
        val cookieHeader = buildPinnedCookies(COUNTRIES.map { it.first })
            .entries.joinToString("; ") { "${it.key}=${it.value}" }
        val html = try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", Http.WEB_UA)
                .header("Accept-Language", "es-ES,es;q=0.9")
                .header("Cookie", cookieHeader)
                .build()
            Net.webClient(connectTimeoutSec = 5L, readTimeoutSec = 7L).newCall(req).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                r.body?.string().orEmpty()
            }
        } catch (_: Exception) {
            return emptyList()
        }
        val parsed = parseEventStations(html)
        if (parsed.isNotEmpty()) {
            eventStationsCache[path] = System.currentTimeMillis() to parsed
        }
        return parsed
    }

    /** Extrae todas las emisoras (id exacto de `.stg-station` + listado mundial completo de `#pickEventStation`). */
    fun parseEventStations(html: String): List<EventStation> {
        val doc = Jsoup.parse(html)
        val byKey = LinkedHashMap<String, EventStation>()

        fun splitTag(raw: String): Pair<String, String> {
            val clean = raw.replace("[]", "").trim()
            val m = TAG_SUFFIX_RX.find(clean)
            return if (m != null) {
                clean.substring(0, m.range.first).trim() to m.groupValues[1].trim()
            } else {
                clean to ""
            }
        }

        fun resolveCountryId(name: String, tag: String): String? {
            if (tag.isNotBlank()) {
                Countries.ofStationName("$name [$tag]")?.let { return it }
                Countries.idOfName(tag)?.let { return it }
            }
            return Countries.ofStationName(name)
        }

        fun addStation(rawLabel: String, id: String) {
            val (name, tag) = splitTag(rawLabel)
            if (name.isBlank() || name == "...") return
            val cid = resolveCountryId(name, tag)
            val key = "${Names.normalize(name)}|${cid ?: tag.lowercase()}"
            val existing = byKey[key]
            if (existing == null) {
                byKey[key] = EventStation(name = name, countryTag = tag, countryId = cid, id = id)
            } else if (existing.id.isBlank() && id.isNotBlank()) {
                byKey[key] = existing.copy(id = id)
            } else if (existing.countryTag.length > 3 && tag.length in 2..3) {
                byKey[key] = existing.copy(countryTag = tag)
            }
        }

        // 1) Emisoras destacadas con ID exacto en la cabecera de la ficha
        for (st in doc.select(".stg-match-stations .stg-station")) {
            val rawTitle = st.attr("title").ifBlank { st.selectFirst("img")?.attr("alt").orEmpty() }
            val src = st.selectFirst("source")?.attr("srcset").orEmpty()
                .ifBlank { st.selectFirst("img")?.attr("src").orEmpty() }
            val id = Regex("-(\\d+)\\.png").find(src)?.groupValues?.get(1) ?: ""
            addStation(rawTitle.substringBefore("·"), id)
        }
        // 2) Listado mundial completo de emisoras (todos los países)
        for (div in doc.select("[id=pickEventStation]")) {
            val label = div.text().trim()
            if (label.isNotBlank()) addStation(label, "")
        }
        return byKey.values.toList()
    }

    private val MULTI_COUNTRY_NETWORKS = setOf(
        "dazn", "dazn 1", "dazn 2", "eurosport", "eurosport 1", "eurosport 2",
        "espn", "bein sports", "bein sports 1", "bein sports 2", "bein sports 3",
        "canal+", "canal+ sport", "sky sports", "premier sports", "premier sports 1",
        "sportklub 1", "sportklub 2", "viaplay", "setanta sports",
    )

    /** Combina los canales iniciales del partido con todos los canales mundiales obtenidos de su ficha. */
    fun mergeEventStations(
        m: Match,
        fetched: List<EventStation>,
        idIndex: Map<Pair<String, String?>, String> = emptyMap(),
        countryIndex: Map<String, String?> = emptyMap(),
    ): Match {
        if (fetched.isEmpty()) return m
        val names = ArrayList<String>(m.channels.size + fetched.size)
        val ids = ArrayList<String>(m.channels.size + fetched.size)
        val seenIds = HashSet<String>()
        val seenKeys = HashSet<String>()
        val seenCountryless = HashSet<String>()

        for (i in m.channels.indices) {
            val nm = m.channels[i]
            val id = m.channelIds.getOrNull(i).orEmpty()
            val ref = refOf(nm, id)
            val clean = nm.replace(TAG_SUFFIX_RX, "").trim()
            val norm = Names.normalize(clean)
            val cid = countryIndex[ref] ?: Countries.ofStationName(nm)
            names += nm
            ids += id
            if (id.isNotBlank()) seenIds += id
            seenKeys += "$norm|${cid.orEmpty()}"
            if (cid == null) seenCountryless += norm
        }
        for (st in fetched) {
            val norm = Names.normalize(st.name)
            val resolvedId = st.id.ifBlank {
                idIndex[norm to st.countryId] ?: idIndex[norm to null].orEmpty()
            }
            if (resolvedId.isNotBlank() && resolvedId in seenIds) continue
            val keyWithCountry = "$norm|${st.countryId.orEmpty()}"
            if (keyWithCountry in seenKeys) continue
            if (st.countryId == null && norm in seenCountryless) continue
            if (norm in seenCountryless && norm !in MULTI_COUNTRY_NETWORKS) continue
            names += st.displayName
            ids += resolvedId
            if (resolvedId.isNotBlank()) seenIds += resolvedId
            seenKeys += keyWithCountry
        }
        return if (names.size == m.channels.size) m else m.copy(channels = names, channelIds = ids)
    }

    /** Traduce nombres de deporte al español aunque una VPN extranjera (Portugal, Francia, Alemania, Italia, Países Bajos…) devuelva otro idioma. */
    fun normalizeSportName(raw: String): String {
        val s = raw.trim()
        if (s.isBlank()) return "Fútbol"
        val key = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace("ß", "ss")
            .replace("ł", "l")
            .replace(Regex("\\s+"), " ")
            .trim()
        return when (key) {
            "football", "soccer", "futbol", "futebol", "fussball", "calcio", "voetbal",
            "pilka nozna", "fotboll", "fotball", "fodbold" -> "Fútbol"
            "basketball", "baloncesto", "basquetebol", "basket", "basket-ball", "basquet",
            "pallacanestro", "basketbal", "koszykowka", "koripallo" -> "Baloncesto"
            "handball", "balonmano", "andebol", "pallamano", "handbal",
            "pilka reczna", "handboll", "handbold" -> "Balonmano"
            "tennis", "tenis" -> "Tenis"
            "athletics", "atletismo", "athletisme", "leichtathletik", "atletica",
            "atletiek", "friidrott", "friidrett" -> "Atletismo"
            "futsal", "futbol sala", "futebol de salao" -> "Fútbol sala"
            "american football", "am. football", "futbol americano", "futebol americano",
            "football americain", "football amer.", "football americano", "am. voetbal" -> "Fútbol americano"
            "ice hockey", "hockey", "hockey hielo", "hockey sobre hielo", "hoquei",
            "hoquei no gelo", "hockey sur glace", "eishockey", "hockey su ghiaccio",
            "ijshockey", "ishockey" -> "Hockey hielo"
            "volleyball", "voleibol", "volley-ball", "volley", "pallavolo",
            "volleybal", "siatkowka" -> "Voleibol"
            "cycling", "ciclismo", "cyclisme", "radsport", "wielrennen", "kolarstwo", "cykling" -> "Ciclismo"
            "boxing", "boxeo", "boxe", "boxen", "pugilato", "boksen", "boks" -> "Boxeo"
            "ufc", "mma", "artes marciales", "artes marciais", "arts martiaux" -> "MMA"
            "motorsport", "motorsports", "motor", "formula 1", "motogp", "automobilismo",
            "desportos motorizados", "sports mecaniques", "motori", "autosport" -> "Motor"
            "baseball", "beisbol", "beisebol" -> "Béisbol"
            "rugby", "raguebi", "rugbi" -> "Rugby"
            "golf", "golfe" -> "Golf"
            "darts", "dardos", "flechettes", "freccette", "darten" -> "Dardos"
            "snooker", "billar" -> "Snooker"
            "alpine ski", "alpine skiing", "esqui alpino", "ski alpin", "sci alpino", "alpineski" -> "Esquí alpino"
            "swimming", "natacion", "natacao", "natation", "schwimmen", "nuoto", "zwemmen" -> "Natación"
            "water polo", "waterpolo", "polo aquatico", "pallanuoto" -> "Waterpolo"
            "padel" -> "Pádel"
            "badminton" -> "Bádminton"
            "table tennis", "tenis de mesa", "tennis de table", "tischtennis",
            "tennistavolo", "tafeltennis" -> "Tenis de mesa"
            "biathlon", "biatlon", "biatlo" -> "Biatlón"
            "winter sports", "deportes de invierno", "esportes de inverno", "sports d'hiver" -> "Deportes de invierno"
            else -> s
        }
    }

    fun to24h(s: String): String? {
        val m = Regex("(\\d{1,2}):(\\d{2})\\s*([AaPp][Mm])?").find(s) ?: return null
        var h = m.groupValues[1].toInt()
        val ampm = m.groupValues[3].uppercase()
        if (ampm == "PM" && h < 12) h += 12
        if (ampm == "AM" && h == 12) h = 0
        return "%02d:%s".format(h, m.groupValues[2])
    }
}
