package es.sincro.tv.data

import es.sincro.tv.App
import kotlin.concurrent.thread

object AutoAssign {
    @Volatile var running = false; private set
    @Volatile var done = 0; private set
    @Volatile var total = 0; private set
    @Volatile var assigned = 0; private set
    @Volatile var error: String? = null; private set

    private val VARIANT = setOf(
        "hd", "fhd", "uhd", "sd", "4k", "8k", "hevc", "h265", "h264", "1080", "1080p", "720", "720p", "3840p", "2160p", "1920p",
        "50fps", "60fps", "raw", "vip", "backup", "bk", "multi", "audio", "hdr", "lq", "hq", "ultra", "tv", "channel", "int",
        "gold", "plus", "live",
    )

    private val TIMESHIFT = Regex("(?<![A-Za-z0-9])\\+\\s?\\d+\\s*[Hh]?\\b")
    fun isTimeshift(name: String) = TIMESHIFT.containsMatchIn(name)

    fun clearMatches(idx: ChannelIndex, name: String, countryId: String? = null): List<Channel> =
        clearMatchesAll(idx, name, countryId).filter {
            !isTimeshift(it.name) && (countryId == null || !Countries.mentionsOtherCountry(it.name, countryId, name))
        }

    private fun clearMatchesAll(idx: ChannelIndex, name: String, countryId: String?): List<Channel> {
        val want = Names.tokens(name)
        if (want.isEmpty()) return emptyList()
        val ranked = idx.rank(name, 80, strict = true, countryId = countryId)
        val exact = ranked.filter { (ch, _) ->
            val have = Names.tokens(ch.name)
            have.containsAll(want) && (have - want).all { it in VARIANT }
        }.map { it.first }
        if (exact.isNotEmpty()) return exact
        val core = want - "1"
        if (core.isEmpty()) return emptyList()
        val loose = if ("1" in want) idx.rank(core.joinToString(" "), 80, strict = true, countryId = countryId) else ranked
        return loose.filter { (ch, _) ->
            val have = Names.tokens(ch.name)
            have.containsAll(core) && (have - core).all { it in VARIANT || it == "1" }
        }.map { it.first }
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
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                running = false
            }
        }
    }
}
