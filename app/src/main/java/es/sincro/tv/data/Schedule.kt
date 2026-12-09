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
        val all = convertFromMadrid(parse(html), Clock.localZone())
        if (all.isEmpty()) throw IOException("No he podido leer la guía de partidos (puede que la web haya cambiado)")
        return upcoming(all, Clock.local())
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
            for (tr in table.select("tr")) {
                if (tr.hasClass("cabeceraCompericion")) { comp = tr.text().trim(); continue }
                val time = tr.selectFirst("td.hora")?.text()?.trim() ?: continue
                var home = tr.selectFirst("td.local")?.text()?.trim().orEmpty()
                val away = tr.selectFirst("td.visitante")?.text()?.trim().orEmpty()
                if (home.isBlank() && away.isBlank()) {
                    home = tr.selectFirst("td.detalles")?.text()?.trim().orEmpty()
                    if (home.isBlank()) continue
                }
                val channels = tr.select("ul.listaCanales li")
                    .map { cleanChannel(it.attr("title").ifBlank { it.text() }) }
                    .filter { it.isNotBlank() && !it.contains("ver en directo", true) }
                    .distinct()
                val rowComp = tr.selectFirst("td.detalles span.ajusteDoslineas")?.text()?.trim().orEmpty()
                out += Match(date, time, rowComp.ifBlank { comp }, home, away, channels)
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
