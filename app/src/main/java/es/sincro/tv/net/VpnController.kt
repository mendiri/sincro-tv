package es.sincro.tv.net

import android.content.Context
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import es.sincro.tv.App
import es.sincro.tv.VpnProfile
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * VPN WireGuard (Proton) integrada en el Fire TV.
 * Mejoras v2.0:
 * - Soporta múltiples perfiles (.conf) y cambio en caliente entre servidores.
 * - Medición de latencia de endpoint para elegir el servidor más rápido.
 */
class VpnController(private val ctx: Context) {
    private val backend by lazy { GoBackend(ctx.applicationContext) }
    @Volatile var state: Tunnel.State = Tunnel.State.DOWN
        private set
    @Volatile var activeConfHash: Int = 0
        private set

    private val tunnel = object : Tunnel {
        override fun getName() = "proton"
        override fun onStateChange(newState: Tunnel.State) { state = newState }
    }

    fun isConfigured(): Boolean = App.instance.prefs.wg.contains("[Interface]", ignoreCase = true)

    @Synchronized
    fun up() {
        val raw = App.instance.prefs.wg
        if (!raw.contains("[Interface]", ignoreCase = true)) return
        val h = raw.hashCode()
        if (state == Tunnel.State.UP && activeConfHash == h) return
        if (state == Tunnel.State.UP) down()
        val cfg = buildConfig(raw)
        state = backend.setState(tunnel, Tunnel.State.UP, cfg)
        activeConfHash = h
        // Limpia sockets del interfaz anterior y da un respiro breve al handshake WireGuard
        runCatching { es.sincro.tv.Http.client.connectionPool.evictAll() }
        Net.resetClients()
        try { Thread.sleep(350) } catch (_: Exception) { }
    }

    @Synchronized
    fun switchProfile(profile: VpnProfile) {
        App.instance.prefs.selectVpnProfile(profile.id)
        if (state == Tunnel.State.UP) down()
        up()
    }

    @Synchronized
    fun down() {
        try { state = backend.setState(tunnel, Tunnel.State.DOWN, null) } catch (_: Exception) { }
        state = Tunnel.State.DOWN
        activeConfHash = 0
        runCatching { es.sincro.tv.Http.client.connectionPool.evictAll() }
        Net.resetClients()
    }

    companion object {
        /** 0.0.0.0/0 sin las redes de casa: así el móvil puede abrir la página de ajustes con la VPN puesta. */
        private val PUBLIC_V4 = listOf(
            "0.0.0.0/5", "8.0.0.0/7", "11.0.0.0/8", "12.0.0.0/6", "16.0.0.0/4", "32.0.0.0/3", "64.0.0.0/2",
            "128.0.0.0/3", "160.0.0.0/5", "168.0.0.0/6", "172.0.0.0/12", "172.32.0.0/11", "172.64.0.0/10",
            "172.128.0.0/9", "173.0.0.0/8", "174.0.0.0/7", "176.0.0.0/4", "192.0.0.0/9", "192.128.0.0/11",
            "192.160.0.0/13", "192.169.0.0/16", "192.170.0.0/15", "192.172.0.0/14", "192.176.0.0/12",
            "192.192.0.0/10", "193.0.0.0/8", "194.0.0.0/7", "196.0.0.0/6", "200.0.0.0/5", "208.0.0.0/4",
        )

        fun fixAllowedIps(text: String): String {
            val dns = Regex("(?im)^\\s*DNS\\s*=\\s*(.+)$").find(text)?.groupValues?.get(1)
                ?.split(',')?.map { it.trim() }
                ?.filter { it.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}")) } ?: emptyList()
            return text.lines().joinToString("\n") { line ->
                val t = line.trim()
                if (t.startsWith("AllowedIPs", true) && t.contains("0.0.0.0/0")) {
                    val ips = PUBLIC_V4 + dns.map { "$it/32" } + (if (t.contains("::/0")) listOf("::/0") else emptyList())
                    "AllowedIPs = " + ips.joinToString(", ")
                } else line
            }
        }

        fun sanitize(text: String): String {
            val clean = text.replace("\r", "")
                .replace(Regex("[\u00A0\u2007\u202F\u2000-\u200A]"), " ")
                .replace(Regex("[\u200B-\u200D\u2060\uFEFF]"), "")
            return clean.lines().joinToString("\n") { line ->
                val m = Regex("(?i)^\\s*(PrivateKey|PublicKey|PresharedKey)\\s*=\\s*(.*)$").find(line)
                if (m != null) "${m.groupValues[1]} = ${m.groupValues[2].replace(Regex("\\s+"), "")}" else line
            }
        }

        const val DEFAULT_MTU = 1280
        const val DEFAULT_KEEPALIVE_SEC = 25

        /**
         * Garantiza MTU = 1280 en [Interface] si el fichero .conf no especifica uno,
         * evitando fragmentación y congelamientos de vídeo IPTV en conexiones de fibra/PPPoE.
         */
        fun ensureMtu(text: String, defaultMtu: Int = DEFAULT_MTU): String {
            if (Regex("(?im)^\\s*MTU\\s*=\\s*\\d+").containsMatchIn(text)) return text
            val lines = text.lines().toMutableList()
            val idx = lines.indexOfFirst { it.trim().equals("[Interface]", ignoreCase = true) }
            if (idx >= 0) {
                lines.add(idx + 1, "MTU = $defaultMtu")
            }
            return lines.joinToString("\n")
        }

        /**
         * Garantiza PersistentKeepalive = 25 en [Peer] si el .conf no incluye uno,
         * evitando que el router NAT cierre el puerto UDP y provoque cortes de varios segundos.
         */
        fun ensureKeepalive(text: String, sec: Int = DEFAULT_KEEPALIVE_SEC): String {
            if (Regex("(?im)^\\s*PersistentKeepalive\\s*=\\s*\\d+").containsMatchIn(text)) return text
            val lines = text.lines().toMutableList()
            val idx = lines.indexOfFirst { it.trim().equals("[Peer]", ignoreCase = true) }
            if (idx >= 0) {
                lines.add(idx + 1, "PersistentKeepalive = $sec")
            }
            return lines.joinToString("\n")
        }

        fun buildConfig(text: String): Config =
            Config.parse(ByteArrayInputStream(ensureKeepalive(ensureMtu(fixAllowedIps(sanitize(text)))).toByteArray()))

        fun extractEndpointHost(text: String): String? {
            val m = Regex("(?im)^\\s*Endpoint\\s*=\\s*\\[?([^\\]:\\s]+)\\]?:\\d+").find(sanitize(text))
            return m?.groupValues?.get(1)
        }

        /** Estima la latencia al servidor del perfil (TCP a 443/80 o ping ICMP). Devuelve ms o -1 si no responde. */
        fun measureLatencyMs(conf: String): Long {
            val host = extractEndpointHost(conf) ?: return -1
            val t0 = System.nanoTime()
            for (port in listOf(443, 80)) {
                try {
                    Socket().use { it.connect(InetSocketAddress(host, port), 1500) }
                    return ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1)
                } catch (e: java.net.ConnectException) {
                    // RST inmediato significa que el host respondió: la latencia de red es real
                    return ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1)
                } catch (_: Exception) { }
            }
            return try {
                val addr = java.net.InetAddress.getByName(host)
                val t1 = System.nanoTime()
                if (addr.isReachable(1500)) ((System.nanoTime() - t1) / 1_000_000L).coerceAtLeast(1) else -1
            } catch (_: Exception) { -1 }
        }

        fun keyReport(text: String): List<String> {
            if (text.isBlank()) return listOf("No hay ninguna configuración guardada.")
            val out = mutableListOf<String>()
            val clean = sanitize(text)
            for (name in listOf("PrivateKey", "PublicKey")) {
                val v = Regex("(?im)^\\s*$name\\s*=\\s*(\\S*)").find(clean)?.groupValues?.get(1)
                out += when {
                    v == null -> "$name: falta. El fichero está incompleto."
                    v.isEmpty() -> "$name: está vacía."
                    else -> try {
                        com.wireguard.crypto.Key.fromBase64(v)
                        "$name: correcta."
                    } catch (_: Throwable) {
                        val bad = v.filterNot { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
                        "$name: NO válida (${v.length} caracteres; debe tener 44 y acabar en «=»" +
                            (if (bad.isNotEmpty()) "; lleva caracteres raros: ${bad.map { "U+%04X".format(it.code) }.distinct().joinToString()}" else "") +
                            (if (v.contains('…') || v.contains("...")) "; parece recortada con «…»" else "") + ")."
                    }
                }
            }
            if (out.all { it.endsWith("correcta.") }) {
                try { buildConfig(text); out += "La configuración completa se lee bien." } catch (e: Throwable) { out += "Otro problema: ${explain(e)}" }
            }
            return out
        }

        fun explain(e: Throwable): String {
            val n = e.javaClass.simpleName + " " + (e.message ?: "") + " " + (e.cause?.javaClass?.simpleName ?: "")
            return when {
                n.contains("KeyFormat") -> "la clave WireGuard no es válida; súbela otra vez con el fichero .conf"
                n.contains("ParseException") || n.contains("BadConfig") -> "la configuración WireGuard está incompleta; súbela con el fichero .conf"
                n.contains("VPN_NOT_AUTHORIZED") || n.contains("NOT_AUTHORIZED") -> "falta darle permiso a la VPN"
                else -> e.message ?: e.javaClass.simpleName
            }
        }
    }
}
