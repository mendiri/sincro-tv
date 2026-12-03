package es.sincro.tv.net

import es.sincro.tv.Http
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Integración con el Control Server HTTP de Gluetun (puerto 8000 por defecto en la Raspberry).
 * Permite consultar el estado real del túnel VPN (IP, país, ciudad) y reiniciarlo/rotar servidor
 * directamente desde el mando del Fire TV o desde el móvil.
 * Si el puerto 8000 no está expuesto en Docker/Portainer, degrada limpiamente sin afectar al proxy 8888.
 */
object GluetunClient {
    data class Status(
        val controlReachable: Boolean,
        val vpnRunning: Boolean = false,
        val ip: String = "",
        val country: String = "",
        val city: String = "",
        val organization: String = "",
        val error: String? = null,
    ) {
        fun summary(): String = when {
            !controlReachable -> error ?: "Control Server no accesible"
            !vpnRunning -> "Túnel detenido"
            country.isNotBlank() && city.isNotBlank() -> "$country ($city) · $ip"
            country.isNotBlank() -> "$country · $ip"
            ip.isNotBlank() -> "Conectado · $ip"
            else -> "Conectado"
        }
    }

    private val JSON_MT = "application/json; charset=utf-8".toMediaType()

    private val fastClient = Http.client.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    /** Deriva la URL del Control Server a partir de [controlOverride] o del host de [proxyHp] con puerto 8000. */
    fun resolveControlBase(proxyHp: String, controlOverride: String = ""): String? {
        val raw = controlOverride.trim()
        if (raw.isNotBlank()) {
            val clean = raw.removeSuffix("/")
            return if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) clean else "http://$clean"
        }
        val (host, _) = Net.parse(proxyHp) ?: return null
        return "http://$host:8000"
    }

    private fun reqBuilder(url: String, apiKey: String): Request.Builder =
        Request.Builder().url(url).apply {
            if (apiKey.isNotBlank()) header("X-API-Key", apiKey.trim())
        }

    fun isControlReachable(baseUrl: String): Boolean {
        val clean = baseUrl.removePrefix("http://").removePrefix("https://").substringBefore('/')
        val (host, port) = Net.parse(clean) ?: return false
        val p = if (clean.contains(':')) port else 8000
        return try {
            Socket().use { it.connect(InetSocketAddress(host, p), 1500) }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Consulta estado del túnel + IP pública en Gluetun. Bloquea. */
    fun status(proxyHp: String, controlOverride: String = "", apiKey: String = ""): Status {
        val base = resolveControlBase(proxyHp, controlOverride)
            ?: return Status(false, error = "Dirección de Raspberry no configurada")
        if (!isControlReachable(base)) {
            return Status(
                controlReachable = false,
                error = "Puerto de control ($base) cerrado. El proxy funciona, pero para rotar VPN desde la tele publica el puerto 8000 en gluetun.",
            )
        }
        return try {
            val vpnResp = fastClient.newCall(reqBuilder("$base/v1/vpn/status", apiKey).build()).execute().use { r ->
                if (r.code == 401 || r.code == 403) {
                    return Status(false, error = "Gluetun pide clave API (X-API-Key) para el puerto de control.")
                }
                if (!r.isSuccessful) return Status(false, error = "Gluetun control respondió HTTP ${r.code}")
                JSONObject(r.body!!.string())
            }
            val running = vpnResp.optString("status").equals("running", true)
            var ip = ""; var country = ""; var city = ""; var org = ""
            if (running) {
                runCatching {
                    fastClient.newCall(reqBuilder("$base/v1/publicip/ip", apiKey).build()).execute().use { r ->
                        if (r.isSuccessful) {
                            val o = JSONObject(r.body!!.string())
                            ip = o.optString("public_ip")
                            country = o.optString("country")
                            city = o.optString("city")
                            org = o.optString("organization")
                        }
                    }
                }
            }
            Status(true, running, ip, country, city, org)
        } catch (e: Exception) {
            Status(false, error = "Error hablando con Gluetun: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Reinicia el túnel VPN dentro de Gluetun (stopped -> running) para obtener un servidor fresco
     * cuando el actual va saturado o da tirones. Bloquea hasta ~10 s.
     */
    fun restartTunnel(proxyHp: String, controlOverride: String = "", apiKey: String = ""): Status {
        val base = resolveControlBase(proxyHp, controlOverride)
            ?: return Status(false, error = "Dirección de Raspberry no configurada")
        if (!isControlReachable(base)) {
            return Status(false, error = "Puerto de control ($base) no accesible. Publica el puerto 8000 en gluetun.")
        }
        return try {
            fun putStatus(st: String): Int =
                fastClient.newCall(
                    reqBuilder("$base/v1/vpn/status", apiKey)
                        .put(JSONObject().put("status", st).toString().toRequestBody(JSON_MT))
                        .build(),
                ).execute().use { it.code }

            val stopCode = putStatus("stopped")
            if (stopCode == 401 || stopCode == 403) {
                return Status(false, error = "Permiso denegado en Gluetun Control (configura X-API-Key o auth/config.toml).")
            }
            Thread.sleep(1500)
            putStatus("running")

            // Esperar a que vuelva a levantar túnel y obtener nueva IP
            var last = Status(true, false)
            repeat(8) {
                Thread.sleep(1200)
                last = status(proxyHp, controlOverride, apiKey)
                if (last.vpnRunning && last.ip.isNotBlank()) return last
            }
            last
        } catch (e: Exception) {
            Status(false, error = "No se pudo reiniciar Gluetun: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
