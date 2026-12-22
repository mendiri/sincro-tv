package es.sincro.tv.data

import es.sincro.tv.Http
import es.sincro.tv.net.Net
import es.sincro.tv.writeAtomic
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.Reader
import java.lang.ref.SoftReference
import java.text.Normalizer

data class Channel(val name: String, val group: String, val url: String) {
    /** Etiqueta corta de calidad extraída del nombre/categoría (incluyendo superíndices Unicode). */
    fun qualityBadge(): String? {
        val n = Normalizer.normalize("$name $group", Normalizer.Form.NFKD).lowercase()
        val raw = Regex("\\braw\\b").containsMatchIn(n)
        val fps = when {
            n.contains("60fps") -> " 60"
            n.contains("50fps") -> " 50"
            else -> ""
        }
        return when {
            n.contains("4k") || n.contains("uhd") || n.contains("3840p") || n.contains("2160") -> if (raw) "4K RAW" else "4K"
            n.contains("hevc") || n.contains("h265") -> "HEVC"
            n.contains("fhd") || n.contains("1080") -> if (raw) "FHD RAW$fps" else "FHD"
            raw -> "RAW$fps"
            Regex("\\bhd\\b").containsMatchIn(n) || n.contains("720") -> "HD"
            Regex("\\bsd\\b").containsMatchIn(n) -> "SD"
            else -> null
        }
    }
}

/**
 * Gestor de lista IPTV v2.0.
 * - Cuando se pasa [db] (Android), guarda los canales en SQLite + FTS4: búsquedas y categorías sin saturar RAM.
 * - El [ChannelIndex] en memoria se guarda con [SoftReference] para liberarse automáticamente durante la reproducción de vídeo si el Fire TV necesita RAM.
 */
class Playlist(private val dir: File, private val db: SincroDb? = null, private val version: Int = 0) {
    @Volatile private var memChannels: List<Channel> = emptyList()
    @Volatile private var idxRef: SoftReference<ChannelIndex>? = null
    @Volatile private var cachedCount: Int = -1

    val channels: List<Channel>
        get() = if (db == null) memChannels else index().channels

    fun count(): Int {
        if (db == null) return memChannels.size
        if (cachedCount >= 0) return cachedCount
        return db.channelCount().also { cachedCount = it }
    }

    fun isEmpty(): Boolean = count() == 0

    /** Búsqueda instantánea: SQLite FTS4 en Android o filtro en memoria en tests JVM. */
    fun search(query: String, limit: Int = 200): List<Channel> {
        if (db != null) return db.searchChannels(query, limit)
        return index().filter(query, limit)
    }

    fun groups(): List<Pair<String, Int>> {
        if (db != null) return db.listGroups()
        return memChannels.groupingBy { it.group.ifBlank { "Sin categoría" } }.eachCount().map { it.key to it.value }
    }

    fun channelsInGroup(group: String): List<Channel> {
        if (db != null) return db.channelsInGroup(group)
        return memChannels.filter { it.group.ifBlank { "Sin categoría" } == group }
    }

    /** Índice para ranking/autoasignación (se reconstruye desde SQLite si el GC lo liberó). */
    fun index(): ChannelIndex {
        idxRef?.get()?.let { return it }
        val built = if (db != null) db.loadIndexData() else ChannelIndex(memChannels)
        idxRef = SoftReference(built)
        return built
    }

    /** Libera el índice de RAM al entrar al reproductor para evitar pausas de GC en vídeo. */
    fun trimMemory() {
        if (db != null) idxRef = null
    }

    private val file get() = File(dir, "playlist.m3u")
    private val urlFile get() = File(dir, "playlist.url")
    private val uaFile get() = File(dir, "playlist.ua")

    val userAgent: String
        get() = try {
            db?.getMeta("ua")?.ifBlank { null } ?: uaFile.readText().ifBlank { Http.UA }
        } catch (_: Exception) { Http.UA }

    @Synchronized
    fun ensureLoaded(url: String, force: Boolean = false, onProgress: ((String) -> Unit)? = null) {
        if (url.isBlank()) throw IOException("Falta el enlace de tu lista de canales")
        val prevUrl = db?.getMeta("url")?.ifBlank { null }
            ?: (if (urlFile.exists()) runCatching { urlFile.readText() }.getOrDefault("") else "")
        val sameUrl = prevUrl == url
        val hasLocalFile = file.exists() && file.length() > 128
        val fileAgeMs = if (hasLocalFile) System.currentTimeMillis() - file.lastModified() else Long.MAX_VALUE
        val dbCount = db?.channelCount() ?: 0
        val dbUpdated = db?.getMeta("updated_at")?.toLongOrNull() ?: 0L
        val dbIdxVer = db?.getMeta("db_index_version")?.toIntOrNull()
            ?: if (dbCount > 0 && (db?.getMeta("app_version")?.toIntOrNull() ?: -1) > 0) DB_INDEX_VERSION else -1

        // Si ya tenemos el playlist.m3u reciente (<12 h) de la misma URL, no lo volvemos a bajar
        val dbFresh = db != null && dbCount > 0 && sameUrl && (System.currentTimeMillis() - dbUpdated < 12 * 3600_000L)
        val fileFresh = hasLocalFile && sameUrl && fileAgeMs < 12 * 3600_000L
        val needDownload = force || !(dbFresh || fileFresh)

        var downloaded = false
        if (needDownload) {
            try {
                download(url, onProgress)
                writeAtomic(urlFile, url)
                db?.setMeta("url", url)
                db?.setMeta("updated_at", System.currentTimeMillis().toString())
                downloaded = true
            } catch (e: Exception) {
                val hasFallback = (db != null && dbCount > 0 && sameUrl) || (hasLocalFile && sameUrl)
                if (!hasFallback) throw e
            }
        }

        if (db != null) {
            val needImport = downloaded || dbCount == 0 || dbIdxVer != DB_INDEX_VERSION
            if (needImport && file.exists()) {
                onProgress?.invoke("Leyendo lista IPTV…")
                val list = file.bufferedReader().use { parse(it) }
                onProgress?.invoke("Guardando ${list.size} canales…")
                db.replaceChannels(list) { done, total ->
                    onProgress?.invoke("Guardando canales: ${done / 1000}k / ${total / 1000}k…")
                }
                db.setMeta("url", url)
                db.setMeta("app_version", version.toString())
                db.setMeta("db_index_version", DB_INDEX_VERSION.toString())
                db.setMeta("updated_at", System.currentTimeMillis().toString())
                cachedCount = list.size
                idxRef = null
            } else {
                if (dbCount > 0 && db.getMeta("db_index_version") == null) {
                    db.setMeta("db_index_version", DB_INDEX_VERSION.toString())
                }
                cachedCount = dbCount
            }
            return
        }

        // Modo sin SQLite (tests JVM)
        if (downloaded || memChannels.isEmpty()) {
            val cached = if (!downloaded) loadCache() else null
            if (cached != null) {
                memChannels = cached.channels
                idxRef = SoftReference(cached)
            } else {
                val list = file.bufferedReader().use { parse(it) }
                val ix = ChannelIndex(list)
                memChannels = list
                idxRef = SoftReference(ix)
                saveCache(ix)
            }
        }
    }

    // ---------- Caché binaria (usada cuando no hay SQLite, p. ej. tests) ----------

    private val cacheFile get() = File(dir, "playlist.cache")
    private fun stamp() = "${file.length()}|${file.lastModified()}|$version|$CACHE_FORMAT"

    private fun saveCache(ix: ChannelIndex) {
        val tmp = File(dir, "playlist.cache.tmp")
        try {
            val pre = ix.precomputed()
            java.io.DataOutputStream(java.io.BufferedOutputStream(tmp.outputStream(), 1 shl 20)).use { o ->
                o.writeUTF(stamp())
                o.writeInt(ix.channels.size)
                for (i in ix.channels.indices) {
                    val c = ix.channels[i]
                    o.writeUTF(c.name); o.writeUTF(c.group); o.writeUTF(c.url)
                    o.writeUTF(pre.toks[i].joinToString(" "))
                    val co = pre.country[i]
                    o.writeBoolean(co != null)
                    if (co != null) o.writeUTF(co.joinToString(","))
                    o.writeUTF(pre.norm[i])
                }
            }
            if (!tmp.renameTo(cacheFile)) tmp.delete()
        } catch (_: Exception) {
            tmp.delete()
        }
    }

    private fun loadCache(): ChannelIndex? = try {
        if (!cacheFile.exists() || !file.exists()) null
        else java.io.DataInputStream(java.io.BufferedInputStream(cacheFile.inputStream(), 1 shl 20)).use { inp ->
            if (inp.readUTF() != stamp()) return@use null
            val n = inp.readInt()
            val list = ArrayList<Channel>(n)
            val toks = arrayOfNulls<Set<String>>(n)
            val country = arrayOfNulls<Set<String>>(n)
            val norm = arrayOfNulls<String>(n)
            for (i in 0 until n) {
                list += Channel(inp.readUTF(), inp.readUTF(), inp.readUTF())
                toks[i] = inp.readUTF().split(' ').filter { it.isNotEmpty() }.toHashSet()
                country[i] = if (inp.readBoolean()) inp.readUTF().split(',').filter { it.isNotEmpty() }.toHashSet() else null
                norm[i] = inp.readUTF()
            }
            @Suppress("UNCHECKED_CAST")
            ChannelIndex(list, ChannelIndex.Precomputed(toks as Array<Set<String>>, country, norm as Array<String>))
        }
    } catch (_: Exception) { null }

    class HttpError(val code: Int) : IOException("error $code")

    private fun saveUa(ua: String) {
        try { writeAtomic(uaFile, ua) } catch (_: Exception) { }
        db?.setMeta("ua", ua)
    }

    private fun download(url: String, onProgress: ((String) -> Unit)? = null) {
        val tried = mutableListOf<String>()
        var authFailed = false
        // Prueba primero el UA que ya funcionó anteriormente
        val savedUa = userAgent
        val uas = (listOf(savedUa) + Http.PLAYER_UAS).distinct()

        for (link in listOf(url, swapScheme(url)).distinct()) {
            val xt = Xtream.from(link)
            var schemeNetworkDead = false
            for (ua in uas) {
                if (schemeNetworkDead) break
                if (xt != null) {
                    try {
                        onProgress?.invoke("Descargando lista (API Xtream)…")
                        writeAtomic(file, xt.toM3u(ua))
                        saveUa(ua)
                        return
                    } catch (_: Xtream.BadLogin) {
                        authFailed = true; tried += "API: usuario o contraseña no válidos"
                    } catch (e: java.net.SocketTimeoutException) {
                        tried += "API: timeout"
                        schemeNetworkDead = true
                    } catch (e: java.net.ConnectException) {
                        tried += "API: sin conexión"
                        schemeNetworkDead = true
                    } catch (e: Exception) {
                        tried += "API: ${e.message}"
                    }
                    if (!schemeNetworkDead) {
                        try {
                            onProgress?.invoke("Descargando lista M3U…")
                            fetchM3u(xt.m3uUrl, ua, onProgress)
                            saveUa(ua)
                            return
                        } catch (e: java.net.SocketTimeoutException) {
                            tried += "get.php: timeout"
                            schemeNetworkDead = true
                        } catch (e: Exception) {
                            tried += "get.php: ${e.message}"
                        }
                    }
                }
                if (!schemeNetworkDead && (xt == null || link != xt.m3uUrl)) {
                    try {
                        onProgress?.invoke("Descargando lista M3U…")
                        fetchM3u(link, ua, onProgress)
                        saveUa(ua)
                        return
                    } catch (e: java.net.SocketTimeoutException) {
                        tried += "enlace: timeout"
                        schemeNetworkDead = true
                    } catch (e: Exception) {
                        tried += "enlace: ${e.message}"
                    }
                }
            }
        }
        val hint = when {
            authFailed -> "Tu proveedor dice que el usuario o la contraseña no son válidos. Comprueba que son los mismos que en TiviMate."
            tried.any { it.contains("401") || it.contains("403") } ->
                "Tu proveedor rechaza la conexión (${tried.first()}). Comprueba usuario, contraseña y servidor."
            else -> "No he podido descargar tu lista (${tried.firstOrNull() ?: "sin respuesta"})"
        }
        throw IOException(hint)
    }

    private fun swapScheme(u: String) = when {
        u.startsWith("https://", true) -> "http://" + u.substring(8)
        u.startsWith("http://", true) -> "https://" + u.substring(7)
        else -> u
    }

    private fun fetchM3u(url: String, ua: String, onProgress: ((String) -> Unit)? = null) {
        val req = Request.Builder().url(url).header("User-Agent", ua).build()
        Net.iptvClient().newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code)
            val tmp = File(dir, "playlist.tmp")
            tmp.outputStream().use { out ->
                val ins = r.body!!.byteStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                var lastMb = -1L
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                    val mb = total / (1024 * 1024)
                    if (mb != lastMb && mb > 0) {
                        lastMb = mb
                        onProgress?.invoke("Descargando lista: $mb MB…")
                    }
                }
            }
            val head = tmp.inputStream().use { String(it.readNBytesCompat(2048)) }
            if (!head.contains("#EXT")) { tmp.delete(); throw IOException("no es una lista M3U") }
            if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
        }
    }

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) { val r = read(buf, off, n - off); if (r < 0) break; off += r }
        return buf.copyOf(off)
    }

    companion object {
        private const val CACHE_FORMAT = 2
        private const val DB_INDEX_VERSION = 2
        private val GROUP = Regex("group-title=\"([^\"]*)\"")
        private val TVG_NAME = Regex("tvg-name=\"([^\"]*)\"")

        fun parse(reader: Reader): List<Channel> {
            val out = ArrayList<Channel>()
            val br = if (reader is BufferedReader) reader else BufferedReader(reader)
            var name: String? = null
            var group = ""
            while (true) {
                val raw = br.readLine() ?: break
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXTINF", true)) {
                    group = GROUP.find(line)?.groupValues?.get(1) ?: ""
                    name = titleOf(line).ifBlank { TVG_NAME.find(line)?.groupValues?.get(1) ?: "" }
                } else if (line.startsWith("#")) {
                    if (line.startsWith("#EXTGRP:", true)) group = line.substringAfter(':').trim()
                } else if (name != null) {
                    val low = line.lowercase()
                    if (!isHeader(name) && !low.contains("/movie/") && !low.contains("/series/") &&
                        !low.endsWith(".mkv") && !low.endsWith(".mp4") && !low.endsWith(".avi")
                    ) {
                        out += Channel(name, group, line)
                    }
                    name = null
                }
            }
            return out
        }

        fun isHeader(name: String) =
            name.contains("##") || name.trim().let { it.isNotEmpty() && it.all { c -> !c.isLetterOrDigit() } }

        private fun titleOf(extinf: String): String {
            var quoted = false
            for (i in extinf.indices) {
                val c = extinf[i]
                if (c == '"') quoted = !quoted
                else if (c == ',' && !quoted) return extinf.substring(i + 1).trim()
            }
            return ""
        }
    }
}

object Names {
    private val NOISE = setOf(
        "hd", "fhd", "uhd", "sd", "4k", "8k", "hevc", "h265", "h264", "1080", "1080p", "720", "720p", "3840p", "2160p", "1920p",
        "50fps", "60fps", "ver", "partido", "gratis", "es", "esp", "spain", "espana", "vip", "raw", "backup", "bkp", "bk",
        "plus", "multi", "audio", "hdr", "ultra", "lq", "hq", "gold", "liveevent", "live",
    )

    private val WORD_NUM = mapOf("one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "six" to "6")

    fun normalize(s: String): String {
        // NFKD convierte superíndices Unicode (ᴿᴬᵂ -> RAW, ᴴᴰ -> HD, ᵁᴴᴰ -> UHD, ³⁸⁴⁰ᴾ -> 3840P, ⁶⁰ᶠᵖˢ -> 60fps)
        var t = Normalizer.normalize(s, Normalizer.Form.NFKD).lowercase().replace(Regex("\\p{M}+"), "")
        t = t.replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
        t = t.replace(Regex("^[^|]{1,12}\\|"), " ")
        t = t.replace(Regex("^[a-z]{2,4}\\s*:"), " ")
        t = t.replace(Regex("#\\s*v\\b"), " vamos ")                    // "#V" / "M.ELLAS #V" -> "vamos"
        t = t.replace(Regex("\\bm\\s*[.+]\\s*"), " movistar ")          // "M+ LALIGA", "M.LALIGA", "M.DEPORTES"
        t = t.replace(Regex("\\b([a-z]{2,})tv\\b"), "$1 tv")            // "LEVANTETV", "CHELSEATV", "VGTV", "SPORTTV", "LALIGATV"
        t = t.replace("laliga4sports", "laliga 4 sport")
        t = t.replace(Regex("\\bla\\s+liga\\b"), "laliga")
        t = t.replace(Regex("\\bliga\\s+de\\s+campeones\\b"), "champions")
        t = t.replace(Regex("\\beurosports\\b"), "eurosport")
        t = t.replace(Regex("\\bsports\\b"), "sport")                   // "Sky Sports" = "Sky Sport", "beIN Sports" = "beIN Sport"
        t = t.replace(Regex("\\bm([2-9])\\b"), "$1")                    // "Bar M2" -> "Bar 2"
        t = t.replace(Regex("\\b([a-z]{2,})(\\d{1,2})\\b"), "$1 $2")    // "ITV2" = "ITV 2", "LA2" = "LA 2"
        t = t.replace(Regex("[^a-z0-9]+"), " ")
        val parts = t.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        // Convierte "one/two/..." en número cuando acompaña a un nombre ("BBC One" -> "bbc 1"), pero no si es la 1ª palabra
        val mapped = parts.mapIndexed { idx, w -> if (idx > 0) (WORD_NUM[w] ?: w) else w }
        return mapped.joinToString(" ")
    }

    fun tokens(s: String): Set<String> = tokensFromNormalized(normalize(s))

    fun tokensFromNormalized(norm: String): Set<String> =
        norm.split(' ').filter { it.isNotBlank() && it !in NOISE }.toSet()

    /** Clave compacta sin espacios ni etiquetas de calidad, para emparejar "Sportitalia" == "Sport Italia". */
    fun compactKey(s: String): String =
        normalize(s).split(' ').filter { it.isNotBlank() && it !in NOISE && it != "tv" }.joinToString("")

    fun key(siteName: String) = tokens(siteName).sorted().joinToString(" ")

    fun score(siteName: String, channelName: String): Double = scoreTokens(tokens(siteName), tokens(channelName))

    fun rank(siteName: String, channels: List<Channel>, limit: Int = 60): List<Channel> =
        ChannelIndex(channels).rank(siteName, limit).map { it.first }

    fun siteCountry(name: String): String? = Countries.ofStationName(name)
    fun channelCountry(name: String, group: String): String? = Countries.ofChannel(name, group)

    /**
     * Puntuación de calidad y estabilidad optimizada para Fire TV Stick 4K Max:
     * prioriza streams RAW / 50-60fps / VIP / PRIME / EXCLUSIVE / FHD / HEVC y relega SD / LQ / backup.
     */
    fun quality(name: String, group: String = "", wantUhd: Boolean = false): Double {
        val n = Normalizer.normalize(name, Normalizer.Form.NFKD).lowercase()
        val g = Normalizer.normalize(group, Normalizer.Form.NFKD).lowercase()
        var q = 0.0
        val rawInName = Regex("\\braw\\b").containsMatchIn(n)
        val rawInGroup = Regex("\\braw\\b").containsMatchIn(g)
        val isRaw = rawInName || rawInGroup
        val is60 = n.contains("60fps") || g.contains("60fps") || n.contains("50fps") || g.contains("50fps")
        val isUhd = n.contains("uhd") || n.contains("4k") || n.contains("3840p") || n.contains("2160")
        val isFhd = n.contains("fhd") || n.contains("1080")
        val isHevc = n.contains("hevc") || n.contains("h265")
        val isHd = Regex("\\bhd\\b").containsMatchIn(n) || n.contains("720")
        val isSd = Regex("\\bsd\\b").containsMatchIn(n)
        val isLq = Regex("\\blq\\b").containsMatchIn(n)
        val isBkp = n.contains("backup") || n.contains("bkp") || Regex("\\bbk\\b").containsMatchIn(n)

        if (wantUhd && isUhd) q += 0.09
        if (rawInName) q += 0.055 else if (rawInGroup && !isSd && !isHd) q += 0.025
        if (is60) q += 0.025
        when {
            isUhd -> q += if (wantUhd) 0.03 else 0.028
            isFhd -> q += 0.035
            isHevc -> q += 0.030
            isHd -> q += 0.012
            isSd -> q -= 0.035
        }
        // Bonus ligero por categorías premium conocidas del proveedor
        if (g.contains("prime") && isRaw) q += 0.015
        if (g.contains("vip") || g.contains("exclusive")) q += 0.010
        if (g.contains("tivify")) q -= 0.012
        if (isLq) q -= 0.04
        if (isBkp) q -= 0.045
        return q
    }

    fun scoreTokens(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var hit = 0.0
        for (t in a) {
            hit += when {
                t in b -> 1.0
                t.length >= 3 && b.any { it.startsWith(t) || t.startsWith(it) && it.length >= 3 } -> 0.6
                else -> 0.0
            }
        }
        if (hit == 0.0) return 0.0
        val extra = (b.size - hit).coerceAtLeast(0.0)
        return (hit / a.size) - 0.04 * extra
    }
}

class ChannelIndex(val channels: List<Channel>, pre: Precomputed? = null) {
    class Precomputed(val toks: Array<Set<String>>, val country: Array<Set<String>?>, val norm: Array<String>)

    private val toks: Array<Set<String>> = pre?.toks ?: Array(channels.size) { Names.tokens(channels[it].name) }
    private val country: Array<Set<String>?> = pre?.country ?: Array(channels.size) { Countries.ofChannelSet(channels[it].name, channels[it].group) }
    private val inverted = HashMap<String, MutableList<Int>>().also { m ->
        toks.forEachIndexed { i, ts -> ts.forEach { t -> m.getOrPut(t) { ArrayList() }.add(i) } }
    }
    private val norm: Array<String> by lazy { pre?.norm ?: Array(channels.size) { Names.normalize(channels[it].name) } }
    private val compactInverted: Map<String, MutableList<Int>> by lazy {
        HashMap<String, MutableList<Int>>().also { m ->
            channels.indices.forEach { i ->
                val ck = Names.compactKey(channels[i].name)
                if (ck.length >= 4) m.getOrPut(ck) { ArrayList(2) }.add(i)
            }
        }
    }

    fun compactMatches(siteName: String, countryId: String?): List<Channel> {
        val ck = Names.compactKey(siteName)
        if (ck.length < 4) return emptyList()
        val idxs = compactInverted[ck] ?: return emptyList()
        val want = Names.siteCountry(siteName) ?: countryId
        return idxs.asSequence()
            .filter { i -> want == null || country[i]?.contains(want) == true }
            .map { channels[it] }
            .toList()
    }

    fun precomputed() = Precomputed(toks, country, norm)

    fun filter(query: String, limit: Int = 500): List<Channel> {
        val q = Names.normalize(query).split(' ').filter { it.isNotBlank() }
        if (q.isEmpty()) return channels.take(limit)
        val out = ArrayList<Channel>()
        for (i in channels.indices) {
            val n = norm[i]
            if (q.all { n.contains(it) }) { out += channels[i]; if (out.size >= limit) break }
        }
        return out
    }

    fun countryOf(i: Int) = country[i]

    fun rank(siteName: String, limit: Int = 60, strict: Boolean = false, countryId: String? = null): List<Pair<Channel, Double>> {
        val a = Names.tokens(siteName)
        if (a.isEmpty()) return emptyList()
        val cands = HashSet<Int>()
        val lists = a.mapNotNull { inverted[it] }.sortedBy { it.size }
        if (lists.isNotEmpty()) {
            if (strict) {
                if (lists.size >= 2) {
                    val x = lists[0]; val y = lists[1]
                    var i = 0; var j = 0
                    while (i < x.size && j < y.size) {
                        val d = x[i] - y[j]
                        if (d == 0) { cands.add(x[i]); i++; j++ } else if (d < 0) i++ else j++
                    }
                } else cands.addAll(lists.first())
            } else {
                lists.forEachIndexed { i, l -> if (i == 0 || l.size <= 4000) cands.addAll(l) }
            }
        }
        if (cands.isEmpty() && !strict) {
            for ((k, v) in inverted) {
                if (a.any { t -> t.length >= 3 && (k.startsWith(t) || t.startsWith(k) && k.length >= 3) }) cands.addAll(v)
            }
        }
        val want = Names.siteCountry(siteName) ?: countryId
        val wantUhd = Regex("(?i)\\b(uhd|4k|3840p)\\b").containsMatchIn(siteName)
        return cands.asSequence()
            .filter { i -> !(strict && want != null && country[i]?.contains(want) != true) }
            .map { i ->
                var sc = Names.scoreTokens(a, toks[i])
                val c = country[i]
                if (want != null && c != null) sc += if (want in c) 0.15 else -0.6
                if (want != null && c == null) sc -= 0.05
                if (want == null && c != null && "16" in c) sc += 0.05
                sc += Names.quality(channels[i].name, channels[i].group, wantUhd)
                channels[i] to sc
            }
            .filter { it.second > 0.3 }
            .sortedByDescending { it.second }
            .take(limit)
            .toList()
    }
}
