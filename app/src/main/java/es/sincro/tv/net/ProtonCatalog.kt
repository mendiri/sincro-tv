package es.sincro.tv.net

import es.sincro.tv.Http
import es.sincro.tv.writeAtomic
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Catálogo oficial de servidores WireGuard de Proton VPN (fuente pública mantenida por Gluetun).
 * Permite elegir cualquiera de los ~1.000 servidores en ~149 países reutilizando tu clave privada de Proton,
 * medir latencia en paralelo y conectar al más rápido del país en 1 clic.
 */
object ProtonCatalog {
    const val CATALOG_URL = "https://raw.githubusercontent.com/qdm12/gluetun-servers/main/pkg/servers/protonvpn.json"

    data class Server(
        val name: String,        // ej. "FR#184"
        val country: String,     // ej. "France"
        val city: String,        // ej. "Marseille"
        val ip: String,          // IPv4 del endpoint
        val pubKey: String,      // wgpubkey
        val stream: Boolean,     // optimizado para streaming
    ) {
        val id get() = "$country|$name|$ip"
        val countryEs get() = countryLabel(country)
        val displayName get() = if (city.isNotBlank()) "$name · $city" else name
        val fullLabel get() = "$countryEs · $displayName"

        fun toJson(): JSONObject = JSONObject()
            .put("n", name)
            .put("c", country)
            .put("ci", city)
            .put("ip", ip)
            .put("pk", pubKey)
            .put("st", stream)

        companion object {
            fun fromJson(o: JSONObject): Server? {
                val ip = o.optString("ip")
                val pk = o.optString("pk")
                val n = o.optString("n")
                if (ip.isBlank() || pk.isBlank() || n.isBlank()) return null
                return Server(n, o.optString("c"), o.optString("ci"), ip, pk, o.optBoolean("st", false))
            }
        }
    }

    data class CountrySummary(val country: String, val labelEs: String, val count: Int, val cities: Int)

    /** Países cercanos / habituales arriba del selector, en orden de prioridad. */
    private val PRIORITY_COUNTRIES = listOf(
        "France", "Portugal", "Spain", "Switzerland", "Netherlands", "Germany",
        "Italy", "United Kingdom", "Belgium", "Ireland", "Luxembourg", "Austria",
        "Sweden", "Norway", "Poland", "United States",
    )

    private val COUNTRY_ES = mapOf(
        "France" to "Francia", "Spain" to "España", "Portugal" to "Portugal", "Switzerland" to "Suiza",
        "Netherlands" to "Países Bajos", "Germany" to "Alemania", "Italy" to "Italia", "United Kingdom" to "Reino Unido",
        "Belgium" to "Bélgica", "Ireland" to "Irlanda", "Luxembourg" to "Luxemburgo", "Austria" to "Austria",
        "Sweden" to "Suecia", "Norway" to "Noruega", "Denmark" to "Dinamarca", "Finland" to "Finlandia",
        "Poland" to "Polonia", "Czech Republic" to "Rep. Checa", "Czechia" to "Rep. Checa", "Greece" to "Grecia",
        "Romania" to "Rumanía", "Hungary" to "Hungría", "Bulgaria" to "Bulgaria", "Croatia" to "Croacia",
        "United States" to "EE. UU.", "Canada" to "Canadá", "Mexico" to "México", "Brazil" to "Brasil",
        "Argentina" to "Argentina", "Colombia" to "Colombia", "Chile" to "Chile", "Japan" to "Japón",
        "Australia" to "Australia", "Andorra" to "Andorra", "Estonia" to "Estonia", "Turkey" to "Turquía",
    )

    fun countryLabel(english: String): String = COUNTRY_ES[english] ?: english

    @Volatile private var memCache: List<Server>? = null

    private fun cacheFile(dir: File) = File(dir, "proton_wg_servers.json")

    /** Parsea el JSON crudo de gluetun-servers filtrando solo los servidores WireGuard con IPv4 válida. */
    fun parseRawGluetunJson(raw: String): List<Server> {
        val root = JSONObject(raw)
        val arr = root.getJSONArray("servers")
        val out = ArrayList<Server>(1200)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (!o.optString("vpn").equals("wireguard", true)) continue
            val pk = o.optString("wgpubkey").trim()
            val name = o.optString("server_name").trim()
            val country = o.optString("country").trim()
            if (pk.isBlank() || name.isBlank() || country.isBlank()) continue
            val ips = o.optJSONArray("ips") ?: continue
            var ipv4 = ""
            for (k in 0 until ips.length()) {
                val cand = ips.optString(k).trim()
                if (cand.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) { ipv4 = cand; break }
            }
            if (ipv4.isBlank()) continue
            out += Server(
                name = name,
                country = country,
                city = o.optString("city").trim(),
                ip = ipv4,
                pubKey = pk,
                stream = o.optBoolean("stream", false),
            )
        }
        return out.distinctBy { it.name + "|" + it.ip }
    }

    /** Carga la lista (de RAM, disco < 3 días, o descargándola de GitHub). Bloquea. */
    fun load(dir: File, forceRefresh: Boolean = false): List<Server> {
        if (!forceRefresh) {
            memCache?.takeIf { it.isNotEmpty() }?.let { return it }
            val f = cacheFile(dir)
            if (f.exists() && System.currentTimeMillis() - f.lastModified() < 3 * 86400_000L) {
                runCatching {
                    val arr = JSONArray(f.readText())
                    val parsed = (0 until arr.length()).mapNotNull { Server.fromJson(arr.getJSONObject(it)) }
                    if (parsed.isNotEmpty()) {
                        memCache = parsed
                        return parsed
                    }
                }
            }
        }
        val req = Request.Builder().url(CATALOG_URL).header("User-Agent", "SincroTV/2.1").build()
        val raw = Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("No se pudo descargar el catálogo Proton (HTTP ${r.code})")
            r.body!!.string()
        }
        val list = parseRawGluetunJson(raw)
        if (list.isEmpty()) throw IOException("El catálogo de servidores Proton llegó vacío")
        memCache = list
        runCatching {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            writeAtomic(cacheFile(dir), arr.toString())
        }
        return list
    }

    /** Países disponibles ordenados con los cercanos/habituales primero y luego alfabéticamente en español. */
    fun countries(servers: List<Server>): List<CountrySummary> {
        val grouped = servers.groupBy { it.country }
        return grouped.map { (c, list) ->
            CountrySummary(c, countryLabel(c), list.size, list.map { it.city }.filter { it.isNotBlank() }.distinct().size)
        }.sortedWith(
            compareBy(
                { val i = PRIORITY_COUNTRIES.indexOf(it.country); if (i < 0) 999 else i },
                { it.labelEs.lowercase() },
            ),
        )
    }

    /** Servidores de un país (priorizando los marcados para streaming). */
    fun serversIn(servers: List<Server>, country: String): List<Server> =
        servers.filter { it.country.equals(country, true) }
            .sortedWith(compareByDescending<Server> { it.stream }.thenBy { it.city }.thenBy { it.name })

    /** Países habituales para cambiar directamente en Gluetun (nombre en inglés que espera Gluetun -> etiqueta ES). */
    val GLUETUN_COUNTRIES: List<Pair<String, String>> = PRIORITY_COUNTRIES.map { it to countryLabel(it) }

    /**
     * Genera un fichero WireGuard completo para [server] reutilizando la PrivateKey (y Address/DNS)
     * del fichero Proton [baseConf] del usuario, incluyendo MTU = 1280 para evitar congelamientos.
     */
    fun buildConfFor(baseConf: String, server: Server): String {
        val clean = VpnController.sanitize(baseConf)
        val privKey = Regex("(?im)^\\s*PrivateKey\\s*=\\s*(\\S+)").find(clean)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("Necesitas subir al menos un fichero .conf de Proton en Ajustes para tener tu PrivateKey.")
        val addr = Regex("(?im)^\\s*Address\\s*=\\s*(.+)$").find(clean)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotBlank() } ?: "10.2.0.2/32"
        val dns = Regex("(?im)^\\s*DNS\\s*=\\s*(.+)$").find(clean)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotBlank() } ?: "10.2.0.1"
        val mtu = Regex("(?im)^\\s*MTU\\s*=\\s*(\\d+)").find(clean)?.groupValues?.get(1)
            ?: VpnController.DEFAULT_MTU.toString()
        return """
            [Interface]
            # Sincro TV Proton Selector
            PrivateKey = $privKey
            Address = $addr
            DNS = $dns
            MTU = $mtu

            [Peer]
            # ${server.name} (${server.countryEs}${if (server.city.isNotBlank()) " · ${server.city}" else ""})
            PublicKey = ${server.pubKey}
            AllowedIPs = 0.0.0.0/0
            Endpoint = ${server.ip}:51820
            PersistentKeepalive = 25
        """.trimIndent() + "\n"
    }

    /** Mide latencia a una IP de servidor Proton. Devuelve ms o -1 si no responde. */
    fun pingIpMs(ip: String): Long {
        val t0 = System.nanoTime()
        for (port in listOf(443, 80)) {
            try {
                Socket().use { it.connect(InetSocketAddress(ip, port), 1200) }
                return ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1)
            } catch (_: java.net.ConnectException) {
                return ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1)
            } catch (_: Exception) { }
        }
        return -1L
    }

    /**
     * Prueba en paralelo hasta [sampleSize] servidores de [country] y devuelve el más rápido junto con su latencia (ms).
     * Bloquea ~1,5 s como máximo.
     */
    fun pickFastestInCountry(servers: List<Server>, country: String, sampleSize: Int = 6): Pair<Server, Long>? {
        val list = serversIn(servers, country)
        if (list.isEmpty()) return null
        // Toma una muestra repartida entre ciudades/servidores de streaming para no probar siempre los mismos
        val streamList = list.filter { it.stream }.ifEmpty { list }
        val sample = if (streamList.size <= sampleSize) streamList else streamList.shuffled().take(sampleSize)
        val pool = Executors.newFixedThreadPool(minOf(sample.size, 6))
        return try {
            val futures = sample.map { srv -> pool.submit<Pair<Server, Long>> { srv to pingIpMs(srv.ip) } }
            val results = futures.mapNotNull { runCatching { it.get() }.getOrNull() }
            val reachable = results.filter { it.second > 0 }.minByOrNull { it.second }
            reachable ?: (sample.first() to -1L)
        } finally {
            pool.shutdownNow()
        }
    }
}
