package es.sincro.tv.data

import es.sincro.tv.Clock
import es.sincro.tv.Http
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class Match(
    val date: String,          // dd/MM/yyyy
    val time: String,          // HH:mm (hora de España)
    val competition: String,
    val home: String,
    val away: String,
    val channels: List<String>,
    val sport: String = "Fútbol",
    /** Código de Live Guide de cada canal (mismo orden que [channels]); vacío si no se sabe. */
    val channelIds: List<String> = emptyList(),
    /** Escudo del equipo local (URL opcional). */
    val homeLogo: String = "",
    /** Escudo del equipo visitante (URL opcional). */
    val awayLogo: String = "",
    /** Logotipo de la competición (URL opcional). */
    val leagueLogo: String = "",
    /** Ruta relativa de la ficha completa del evento en Live Guide (ej. "/es/event/.../1655719"). */
    val eventUrl: String = "",
) {
    /** Claves de los canales ("#código" o nombre), en el orden de [channels]. */
    val refs get() = channels.mapIndexed { i, n -> refOf(n, channelIds.getOrNull(i)) }
    val title get() = if (away.isBlank()) home else "$home – $away"
    val isFootball get() = sport.isBlank() || sport.equals("Fútbol", true) || sport.equals("Football", true)

    fun involvesAny(teams: String) = teams.split(',', ';', '\n').any { it.isNotBlank() && involves(it.trim()) }

    fun involves(team: String): Boolean {
        val t = Names.normalize(team)
        if (t.isBlank()) return false
        return Names.normalize(home) == t || Names.normalize(away) == t ||
            Names.normalize(home).contains(t) || Names.normalize(away).contains(t)
    }

    /** Duración típica estimada en minutos según deporte, para barra de progreso y estado EN DIRECTO. */
    fun estimatedDurationMin(): Int = when (Follow.sportKey(sport)) {
        "baloncesto" -> 120
        "balonmano" -> 95
        "tenis" -> 150
        "mma" -> 180
        else -> 115 // fútbol (90 + descanso + añadido)
    }

    /**
     * Si el partido está en directo ahora mismo según [now], devuelve el progreso (0f..1f) y minutos transcurridos.
     * Devuelve null si aún no ha empezado o ya terminó.
     */
    fun liveProgress(now: Calendar): Pair<Float, Int>? {
        val today = Schedule.formatDate(now)
        if (date != today) return null
        val startMin = Schedule.minutesOf(time) ?: return null
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val elapsed = nowMin - startMin
        val dur = estimatedDurationMin()
        if (elapsed !in 0..dur) return null
        return (elapsed.toFloat() / dur).coerceIn(0.02f, 1f) to elapsed
    }

    fun isLive(now: Calendar): Boolean = liveProgress(now) != null
}

/** Partidos y canales sacados de futbolenlatv.es (guía de respaldo o alternativa). */
object Schedule {
    @Volatile private var cachedTeamLogos: Map<String, String> = emptyMap()
    @Volatile private var cachedTeamLogosAt: Long = 0L

    fun formatDate(cal: Calendar): String =
        SimpleDateFormat("dd/MM/yyyy", Locale.US).apply { timeZone = cal.timeZone }.format(cal.time)

    fun fetch(): List<Match> {
        val req = Request.Builder().url("https://www.futbolenlatv.es/")
            .header("User-Agent", Http.WEB_UA)
            .header("Accept-Language", "es-ES,es;q=0.9")
            .build()
        val html = Http.client.newCall(req).execute().use {
            if (!it.isSuccessful) throw IOException("La guía de partidos respondió con error ${it.code}")
            it.body!!.string()
        }
        val parsed = parse(html)
        val logos = extractTeamLogos(parsed)
        if (logos.isNotEmpty()) {
            cachedTeamLogos = logos
            cachedTeamLogosAt = System.currentTimeMillis()
        }
        val all = convertFromMadrid(parsed, Clock.localZone())
        if (all.isEmpty()) throw IOException("No he podido leer la guía de partidos (puede que la web haya cambiado)")
        return upcoming(all, Clock.local())
    }

    /** Descarga una sola vez (caché 6 h) el mapa equipo → escudo PNG 32px desde futbolenlatv.es. Nunca lanza error. */
    fun fetchTeamLogosCached(): Map<String, String> {
        val now = System.currentTimeMillis()
        if (cachedTeamLogos.isNotEmpty() && now - cachedTeamLogosAt < 6 * 3600_000L) {
            return cachedTeamLogos
        }
        return try {
            val fast = Http.client.newBuilder()
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val req = Request.Builder().url("https://www.futbolenlatv.es/")
                .header("User-Agent", Http.WEB_UA)
                .header("Accept-Language", "es-ES,es;q=0.9")
                .build()
            val html = fast.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return cachedTeamLogos
                r.body?.string().orEmpty()
            }
            val map = extractTeamLogos(parse(html))
            if (map.isNotEmpty()) {
                cachedTeamLogos = map
                cachedTeamLogosAt = now
            }
            cachedTeamLogos
        } catch (_: Exception) {
            cachedTeamLogos
        }
    }

    /** Normaliza nombres de equipos quitando siglas comunes (FC, CF, CD, UD, SC...) para cruzar escudos entre guías. */
    fun teamKey(name: String): String {
        val n = Names.normalize(name)
        val stripped = n.replace(Regex("\\b(fc|cf|cd|ud|rcd|sd|ad|rc|ca|ac|as|sc|ss|afc|bfc|ssc|rb|sv|tsg|vfb|vfl|fsv|bsc|club|de|del|la|el|the)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (stripped.length >= 3) stripped else n
    }

    fun extractTeamLogos(matches: List<Match>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        fun put(name: String, logo: String) {
            if (name.isBlank() || logo.isBlank()) return
            val full = Names.normalize(name)
            val short = teamKey(name)
            if (full.isNotBlank()) out.putIfAbsent(full, logo)
            if (short.isNotBlank()) out.putIfAbsent(short, logo)
        }
        for (m in matches) {
            put(m.home, m.homeLogo)
            put(m.away, m.awayLogo)
        }
        return out
    }

    /** Rellena [Match.homeLogo] y [Match.awayLogo] en partidos de fútbol a partir del mapa de escudos. */
    fun enrichLogos(matches: List<Match>, logos: Map<String, String>): List<Match> {
        if (logos.isEmpty()) return matches
        fun find(name: String): String {
            if (name.isBlank()) return ""
            return logos[Names.normalize(name)] ?: logos[teamKey(name)] ?: ""
        }
        return matches.map { m ->
            if (!m.isFootball) m
            else {
                val hl = m.homeLogo.ifBlank { find(m.home) }
                val al = m.awayLogo.ifBlank { find(m.away) }
                if (hl == m.homeLogo && al == m.awayLogo) m else m.copy(homeLogo = hl, awayLogo = al)
            }
        }
    }

    private fun resolveImg(img: org.jsoup.nodes.Element?): String {
        img ?: return ""
        val raw = img.attr("alt-img").ifBlank { img.attr("src") }.trim()
        if (raw.isBlank() || raw.startsWith("data:", true)) return ""
        return when {
            raw.startsWith("http://", true) || raw.startsWith("https://", true) -> raw
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "https://www.futbolenlatv.es$raw"
            else -> "https://www.futbolenlatv.es/$raw"
        }
    }

    /** Convierte partidos en hora de Europe/Madrid a la zona horaria [targetZone] del dispositivo. */
    fun convertFromMadrid(list: List<Match>, targetZone: java.util.TimeZone): List<Match> {
        val madrid = java.util.TimeZone.getTimeZone("Europe/Madrid")
        if (targetZone.id == madrid.id) return list
        val inFmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US).apply { timeZone = madrid }
        val outDate = SimpleDateFormat("dd/MM/yyyy", Locale.US).apply { timeZone = targetZone }
        val outTime = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = targetZone }
        return list.map { m ->
            val parsed = runCatching { inFmt.parse("${m.date} ${m.time}") }.getOrNull() ?: return@map m
            m.copy(date = outDate.format(parsed), time = outTime.format(parsed))
        }
    }

    fun parse(html: String): List<Match> {
        val doc = Jsoup.parse(html)
        val out = ArrayList<Match>()
        for (table in doc.select("table.tablaPrincipal")) {
            val head = table.selectFirst("tr.cabeceraTabla")?.text() ?: continue
            val date = Regex("\\d{2}/\\d{2}/\\d{4}").find(head)?.value ?: continue
            var comp = ""
            var compLogo = ""
            for (tr in table.select("tr")) {
                if (tr.hasClass("cabeceraCompericion")) {
                    comp = tr.text().trim()
                    compLogo = resolveImg(tr.selectFirst("img"))
                    continue
                }
                val time = tr.selectFirst("td.hora")?.text()?.trim() ?: continue
                val localTd = tr.selectFirst("td.local")
                val awayTd = tr.selectFirst("td.visitante")
                var home = localTd?.text()?.trim().orEmpty()
                val away = awayTd?.text()?.trim().orEmpty()
                val homeLogo = resolveImg(localTd?.selectFirst("img"))
                val awayLogo = resolveImg(awayTd?.selectFirst("img"))
                if (home.isBlank() && away.isBlank()) {
                    home = tr.selectFirst("td.detalles")?.text()?.trim().orEmpty()
                    if (home.isBlank()) continue
                }
                val channels = tr.select("ul.listaCanales li")
                    .map { cleanChannel(it.attr("title").ifBlank { it.text() }) }
                    .filter { it.isNotBlank() && !it.contains("ver en directo", true) }
                    .distinct()
                val rowComp = tr.selectFirst("td.detalles span.ajusteDoslineas")?.text()?.trim().orEmpty()
                out += Match(
                    date = date,
                    time = time,
                    competition = rowComp.ifBlank { comp },
                    home = home,
                    away = away,
                    channels = channels,
                    homeLogo = homeLogo,
                    awayLogo = awayLogo,
                    leagueLogo = compLogo,
                )
            }
        }
        return out
    }

    fun cleanChannel(s: String): String = s
        .replace(Regex("(?i)\\s*:\\s*ver partido.*$"), "")
        .replace(Regex("(?i)\\s*\\(ver gratis\\)"), "")
        .trim()

    /** Hoy (sin los que ya terminaron) y mañana, ordenados por día y hora. */
    fun upcoming(all: List<Match>, now: Calendar): List<Match> {
        val today = formatDate(now)
        val tomorrow = formatDate((now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) })
        val minuteNow = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return all.filter { m ->
            when (m.date) {
                today -> minutesOf(m.time)?.let { it + 130 >= minuteNow } ?: true
                tomorrow -> true
                else -> false
            }
        }.sortedWith(compareBy({ if (it.date == today) 0 else 1 }, { minutesOf(it.time) ?: 0 }))
    }

    fun minutesOf(t: String): Int? {
        val p = Regex("(\\d{1,2}):(\\d{2})").find(t) ?: return null
        return p.groupValues[1].toInt() * 60 + p.groupValues[2].toInt()
    }
}
