package es.sincro.tv.net

import com.wireguard.android.backend.Tunnel
import es.sincro.tv.App
import es.sincro.tv.Http
import es.sincro.tv.NetworkMode
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Gestor de red IPTV v2.0.
 * - Soporta 4 modos: AUTO (Gluetun -> fallback WireGuard), GLUETUN, WIREGUARD y DIRECT.
 * - Verifica salud real de Gluetun sin quedarse atascado en un estado antiguo.
 * - Mantiene un cliente OkHttp dedicado para streaming de vídeo con pool y timeouts afinados.
 */
object Net {
    @Volatile var viaRaspberry = false
        private set
    @Volatile var raspberryProblem: String? = null
        private set
    @Volatile var lastExitCountry: String = ""
        private set
    @Volatile var lastExitIp: String = ""
        private set
    @Volatile var lastCheckMs: Long = 0L
        private set

    @Volatile private var apiClient: OkHttpClient? = null
    @Volatile private var streamClient: OkHttpClient? = null

    /** "192.168.0.12:8888" -> (host, puerto). Sin puerto, 8888. */
    fun parse(hp: String): Pair<String, Int>? {
        val t = hp.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (t.isBlank()) return null
        val host = t.substringBeforeLast(':', t)
        val port = t.substringAfterLast(':', "").toIntOrNull() ?: 8888
        return if (host.isBlank() || port !in 1..65535) null else host to port
    }

    fun reachable(hp: String, timeoutMs: Int = 1800): Boolean {
        val (h, port) = parse(hp) ?: return false
        return try {
            Socket().use { it.connect(InetSocketAddress(h, port), timeoutMs) }
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun resetClients() {
        apiClient = null
        streamClient = null
    }

    /**
     * Prepara la ruta de red según [NetworkMode].
     * Si [forceCheck] es false y la comprobación fue hace menos de 20 s con estado sano, evita bloquear.
     * Devuelve mensaje de error si falló la ruta elegida. Bloquea: llamar fuera del hilo principal.
     */
    fun prepare(app: App, forceCheck: Boolean = true): String? {
        val now = System.currentTimeMillis()
        if (!forceCheck && now - lastCheckMs < 20_000L) {
            if (viaRaspberry && app.prefs.networkMode in setOf(NetworkMode.AUTO, NetworkMode.GLUETUN)) return null
            if (!viaRaspberry && app.prefs.networkMode == NetworkMode.WIREGUARD && app.vpn.state == Tunnel.State.UP) return null
            if (app.prefs.networkMode == NetworkMode.DIRECT) return null
        }

        val p = app.prefs
        resetClients()
        raspberryProblem = null
        lastCheckMs = now

        when (p.networkMode) {
            NetworkMode.DIRECT -> {
                viaRaspberry = false
                if (app.vpn.state == Tunnel.State.UP) app.vpn.down()
                return null
            }
            NetworkMode.GLUETUN -> {
                if (p.proxy.isBlank()) {
                    viaRaspberry = false
                    raspberryProblem = "falta la dirección de la Raspberry"
                    return raspberryProblem
                }
                if (reachable(p.proxy)) {
                    viaRaspberry = true
                    if (app.vpn.state == Tunnel.State.UP) app.vpn.down()
                    refreshExitInfoQuietly(p.proxy, p.gluetunControl, p.gluetunApiKey)
                    return null
                }
                viaRaspberry = false
                raspberryProblem = "la Raspberry (${p.proxy}) no responde"
                return raspberryProblem
            }
            NetworkMode.WIREGUARD -> {
                viaRaspberry = false
                if (!app.vpn.isConfigured()) return "no hay ningún perfil WireGuard configurado"
                return try { app.vpn.up(); null } catch (e: Exception) { VpnController.explain(e) }
            }
            NetworkMode.AUTO -> {
                if (p.proxy.isNotBlank()) {
                    if (reachable(p.proxy)) {
                        viaRaspberry = true
                        if (app.vpn.state == Tunnel.State.UP) app.vpn.down()
                        refreshExitInfoQuietly(p.proxy, p.gluetunControl, p.gluetunApiKey)
                        return null
                    }
                    raspberryProblem = "la Raspberry (${p.proxy}) no responde"
                }
                viaRaspberry = false
                if (!app.vpn.isConfigured()) return raspberryProblem
                return try { app.vpn.up(); null } catch (e: Exception) { VpnController.explain(e) }
            }
        }
    }

    /** Actualiza el país/IP mostrados en cabecera tras rotar o cambiar país en Gluetun. */
    fun updateExitInfo(st: GluetunClient.Status) {
        if (st.controlReachable && st.vpnRunning) {
            lastExitCountry = listOf(st.country, st.city).filter { it.isNotBlank() }.joinToString(" · ")
            lastExitIp = st.ip
        }
    }

    private fun refreshExitInfoQuietly(proxyHp: String, controlOverride: String, apiKey: String) {
        updateExitInfo(GluetunClient.status(proxyHp, controlOverride, apiKey))
    }

    /** Cliente OkHttp para guía deportiva y directorios web: usa Gluetun si está activo para esquivar bloqueos de Cloudflare/LaLiga. */
    fun webClient(connectTimeoutSec: Long = 7L, readTimeoutSec: Long = 20L): OkHttpClient =
        Http.client.newBuilder()
            .proxy(safeCurrentProxy())
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .build()

    /** Cliente OkHttp para descargas de lista IPTV (M3U / API Xtream grandes). */
    fun iptvClient(): OkHttpClient = apiClient ?: run {
        val proxy = currentProxy()
        Http.client.newBuilder()
            .proxy(proxy)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
            .also { apiClient = it }
    }

    /**
     * Cliente OkHttp optimizado específicamente para streaming continuo (ExoPlayer):
     * fuerza HTTP/1.1 (más estable sobre proxies HTTP como Gluetun :8888 y servidores IPTV),
     * pool independiente, conexión rápida y lectura estable para evitar cortes y failover rápido.
     */
    fun iptvStreamClient(): OkHttpClient = streamClient ?: run {
        val proxy = currentProxy()
        OkHttpClient.Builder()
            .proxy(proxy)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(6, 2, TimeUnit.MINUTES))
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
            .also { streamClient = it }
    }

    internal fun proxyFor(viaProxy: Boolean, proxySpec: String): Proxy {
        val hp = if (viaProxy) parse(proxySpec) else null
        return hp?.let { Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(it.first, it.second)) } ?: Proxy.NO_PROXY
    }

    private fun safeCurrentProxy(): Proxy = runCatching {
        proxyFor(viaRaspberry, App.instance.prefs.proxy)
    }.getOrDefault(Proxy.NO_PROXY)

    private fun currentProxy(): Proxy = proxyFor(viaRaspberry, App.instance.prefs.proxy)

    /** Etiqueta corta de la ruta activa para mostrar en TV y OSD. */
    fun activeRouteLabel(app: App): String {
        val p = app.prefs
        return when {
            viaRaspberry -> {
                val exit = if (lastExitCountry.isNotBlank()) " · $lastExitCountry" else ""
                "Gluetun (${p.proxy}$exit)"
            }
            app.vpn.state == Tunnel.State.UP -> {
                val name = p.activeProtonLabel.ifBlank { p.activeVpnProfile()?.name ?: "Proton WireGuard" }
                "VPN $name"
            }
            p.networkMode == NetworkMode.DIRECT -> "Red directa"
            raspberryProblem != null -> raspberryProblem!!
            else -> "Sin VPN"
        }
    }

    /** Comprueba por qué país sale el proxy HTTP (funciona aunque el puerto 8000 de control esté cerrado). */
    fun testProxy(hp: String): String {
        val (h, port) = parse(hp) ?: return "la dirección no es válida (ej. 192.168.0.12:8888)."
        if (!reachable(hp)) return "no responde en $h:$port. ¿Está encendido gluetun y publicado ese puerto?"
        return try {
            val c = Http.client.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(h, port)))
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            val body = c.newCall(Request.Builder().url("http://ip-api.com/json/?fields=status,country,city,query").build())
                .execute().use { it.body!!.string() }
            val o = JSONObject(body)
            val country = o.optString("country", "?")
            val city = o.optString("city", "")
            val ip = o.optString("query", "?")
            lastExitCountry = listOf(country, city).filter { it.isNotBlank() }.joinToString(" · ")
            lastExitIp = ip
            val place = if (city.isNotBlank()) "$country, $city" else country
            "funciona: sale por $place (IP $ip)."
        } catch (e: Exception) {
            "responde, pero no deja salir a internet (${e.message ?: e.javaClass.simpleName})."
        }
    }
}
