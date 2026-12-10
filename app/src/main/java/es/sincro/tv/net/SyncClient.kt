package es.sincro.tv.net

import android.os.Build
import es.sincro.tv.App
import es.sincro.tv.Clock
import es.sincro.tv.Updater
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.Proxy
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Cliente de sincronización centralizada con el micro-servicio `sincro-sync` en la Raspberry Pi.
 * Usa siempre conexión directa en red local (Proxy.NO_PROXY) para no pasar por Gluetun ni por la VPN.
 */
object SyncClient {
    enum class Mode { AUTO, FORCE_PULL, FORCE_PUSH }
    enum class Action { PULLED, PUSHED, UP_TO_DATE, ERROR, DISABLED }

    data class RemoteState(
        val ok: Boolean,
        val hasConfig: Boolean = false,
        val revision: Long = 0L,
        val updatedAt: Long = 0L,
        val device: String = "",
        val payload: JSONObject? = null,
        val error: String? = null,
    )

    data class SyncResult(
        val ok: Boolean,
        val action: Action,
        val revision: Long = 0L,
        val message: String,
        val appliedChanges: List<String> = emptyList(),
    )

    private val JSON_MT = "application/json; charset=utf-8".toMediaType()
    private val syncLock = Any()

    private val lanClient: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .build()

    /** Normaliza la URL del servidor de sincronización (acepta "192.168.0.12", "192.168.0.12:8085" o "http://..."). */
    fun normalizeBaseUrl(raw: String): String? {
        var s = raw.trim()
        if (s.isBlank()) return null
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) {
            s = "http://$s"
        }
        s = s.trimEnd('/')
        if (s.endsWith("/config", true)) s = s.dropLast(7).trimEnd('/')
        if (s.endsWith("/health", true)) s = s.dropLast(7).trimEnd('/')
        val schemeEnd = s.indexOf("://")
        if (schemeEnd < 0) return null
        val rest = s.substring(schemeEnd + 3)
        val hostPort = rest.substringBefore('/')
        if (hostPort.isBlank()) return null
        return if (!hostPort.contains(':')) {
            val path = rest.substringAfter('/', "")
            val suffix = if (path.isBlank()) "" else "/$path"
            "${s.substring(0, schemeEnd + 3)}$hostPort:8085$suffix"
        } else {
            s
        }
    }

    /** Construye una huella SHA-256 estable del contenido sincronizable (ignorando la versión de la app y la URL local de sync). */
    fun buildFingerprint(exportJson: JSONObject): String {
        val copy = JSONObject(exportJson.toString())
        copy.remove("version")
        copy.optJSONObject("ajustes")?.let { aj ->
            aj.remove("syncUrl")
            aj.remove("syncToken")
        }
        val canonical = canonicalString(copy)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun canonicalString(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val keys = v.keys().asSequence().toList().sorted()
            keys.joinToString(",", "{", "}") { k ->
                JSONObject.quote(k) + ":" + canonicalString(v.opt(k))
            }
        }
        is JSONArray -> {
            (0 until v.length()).joinToString(",", "[", "]") { i ->
                canonicalString(v.opt(i))
            }
        }
        is String -> JSONObject.quote(v)
        else -> v.toString()
    }

    private fun reqBuilder(url: String, token: String, device: String = ""): Request.Builder =
        Request.Builder().url(url).apply {
            if (token.isNotBlank()) header("X-Sync-Token", token.trim())
            if (device.isNotBlank()) header("X-Device", device)
        }

    fun fetch(rawUrl: String, token: String = ""): RemoteState {
        val base = normalizeBaseUrl(rawUrl) ?: return RemoteState(false, error = "URL de sincronización no configurada")
        return try {
            lanClient.newCall(reqBuilder("$base/config", token).build()).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                if (r.code == 401 || r.code == 403) {
                    return RemoteState(false, error = "Token de sincronización rechazado (HTTP ${r.code})")
                }
                if (!r.isSuccessful) {
                    return RemoteState(false, error = "El servidor respondió HTTP ${r.code}")
                }
                val o = JSONObject(txt)
                val hasCfg = o.optBoolean("hasConfig", false)
                RemoteState(
                    ok = o.optBoolean("ok", true),
                    hasConfig = hasCfg,
                    revision = o.optLong("revision", 0L),
                    updatedAt = o.optLong("updatedAt", 0L),
                    device = o.optString("device", ""),
                    payload = if (hasCfg) o.optJSONObject("payload") else null,
                    error = o.optString("error").ifBlank { null },
                )
            }
        } catch (e: Exception) {
            RemoteState(false, error = "No se pudo conectar con $base (${e.message ?: e.javaClass.simpleName})")
        }
    }

    fun push(rawUrl: String, token: String, payload: JSONObject, device: String): RemoteState {
        val base = normalizeBaseUrl(rawUrl) ?: return RemoteState(false, error = "URL de sincronización no configurada")
        val bodyObj = JSONObject()
            .put("device", device)
            .put("payload", payload)
        return try {
            val req = reqBuilder("$base/config", token, device)
                .put(bodyObj.toString().toRequestBody(JSON_MT))
                .build()
            lanClient.newCall(req).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                if (r.code == 401 || r.code == 403) {
                    return RemoteState(false, error = "Token de sincronización rechazado (HTTP ${r.code})")
                }
                if (!r.isSuccessful) {
                    val err = runCatching { JSONObject(txt).optString("error") }.getOrNull().orEmpty()
                    return RemoteState(false, error = err.ifBlank { "El servidor respondió HTTP ${r.code}" })
                }
                val o = JSONObject(txt)
                RemoteState(
                    ok = o.optBoolean("ok", true),
                    hasConfig = true,
                    revision = o.optLong("revision", 0L),
                    updatedAt = o.optLong("updatedAt", 0L),
                    device = o.optString("device", device),
                )
            }
        } catch (e: Exception) {
            RemoteState(false, error = "Error subiendo a $base (${e.message ?: e.javaClass.simpleName})")
        }
    }

    private fun deviceLabel(): String {
        val model = runCatching { Build.MODEL }.getOrNull().orEmpty().trim()
        val ip = es.sincro.tv.lanAddress().orEmpty()
        return listOf(model.ifBlank { "Fire TV" }, ip).filter { it.isNotBlank() }.joinToString(" · ")
    }

    private fun fmtHour(ms: Long): String =
        SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = Clock.localZone() }.format(Date(ms))

    /**
     * Sincroniza la configuración local de [app] con la Raspberry Pi. Bloquea (llamar en hilo IO).
     * - AUTO: descarga si la Raspberry tiene una revisión más nueva; si está vacía o hubo cambios locales, sube.
     * - FORCE_PULL: sobrescribe este dispositivo con la configuración maestra de la Raspberry.
     * - FORCE_PUSH: sube la configuración de este dispositivo como nueva revisión maestra.
     */
    fun sync(app: App, mode: Mode = Mode.AUTO): SyncResult = synchronized(syncLock) {
        val p = app.prefs
        val base = normalizeBaseUrl(p.syncUrl)
            ?: return SyncResult(false, Action.DISABLED, message = "Sincronización con Raspberry desactivada")
        val token = p.syncToken
        val device = deviceLabel()

        fun doPush(labelPrefix: String): SyncResult {
            val payload = p.exportJson(includeSecrets = true, appVersion = Updater.installedName(app))
            val fp = buildFingerprint(payload)
            val pushed = push(base, token, payload, device)
            if (!pushed.ok) {
                p.syncLastMsg = pushed.error ?: "Error al subir configuración"
                return SyncResult(false, Action.ERROR, p.syncRevision, p.syncLastMsg)
            }
            val now = Clock.now()
            p.syncRevision = pushed.revision
            p.syncLastHash = fp
            p.syncLastAt = now
            p.syncLastMsg = "$labelPrefix (rev ${pushed.revision} · ${fmtHour(now)})"
            return SyncResult(true, Action.PUSHED, pushed.revision, p.syncLastMsg)
        }

        if (mode == Mode.FORCE_PUSH) {
            return doPush("Subido a Raspberry")
        }

        val remote = fetch(base, token)
        if (!remote.ok) {
            p.syncLastMsg = remote.error ?: "Raspberry no accesible"
            return SyncResult(false, Action.ERROR, p.syncRevision, p.syncLastMsg)
        }

        if (!remote.hasConfig || remote.payload == null) {
            return if (mode == Mode.FORCE_PULL) {
                SyncResult(false, Action.ERROR, 0L, "La Raspberry todavía no tiene ninguna configuración guardada. Súbela primero desde el Fire TV ya configurado.")
            } else {
                doPush("Inicializado en Raspberry")
            }
        }

        val shouldPull = mode == Mode.FORCE_PULL || remote.revision > p.syncRevision || p.syncRevision == 0L
        if (shouldPull) {
            val applied = try {
                app.applyingRemoteSync = true
                p.importJson(remote.payload)
            } catch (e: Exception) {
                p.syncLastMsg = "Error aplicando configuración remota: ${e.message}"
                return SyncResult(false, Action.ERROR, p.syncRevision, p.syncLastMsg)
            } finally {
                app.applyingRemoteSync = false
            }
            // Limpia clientes HTTP en caché para aplicar proxy/red descargados en la siguiente preparación
            Net.resetClients()
            if (p.radioOn && p.radioUrl.isNotBlank()) app.radio.setDelay(p.delay)

            val now = Clock.now()
            val afterFp = buildFingerprint(p.exportJson(includeSecrets = true, appVersion = ""))
            p.syncRevision = remote.revision
            p.syncLastHash = afterFp
            p.syncLastAt = now
            p.syncLastMsg = "Sincronizado desde Raspberry (rev ${remote.revision} · ${fmtHour(now)})"
            return SyncResult(true, Action.PULLED, remote.revision, p.syncLastMsg, applied)
        }

        // Misma revisión (o local más nueva): si hubo cambios locales pendientes, los sube
        val localFp = buildFingerprint(p.exportJson(includeSecrets = true, appVersion = ""))
        if (p.syncLastHash.isNotBlank() && localFp != p.syncLastHash) {
            return doPush("Cambios subidos a Raspberry")
        }

        val now = Clock.now()
        if (p.syncLastHash.isBlank()) p.syncLastHash = localFp
        p.syncLastAt = now
        p.syncLastMsg = "Al día con Raspberry (rev ${remote.revision} · ${fmtHour(now)})"
        return SyncResult(true, Action.UP_TO_DATE, remote.revision, p.syncLastMsg)
    }

    /** Sube cambios locales solo si el contenido ha cambiado respecto al último estado sincronizado. */
    fun pushIfChanged(app: App): SyncResult = synchronized(syncLock) {
        val p = app.prefs
        if (p.syncUrl.isBlank()) return SyncResult(false, Action.DISABLED, message = "Desactivado")
        val payload = p.exportJson(includeSecrets = true, appVersion = Updater.installedName(app))
        val fp = buildFingerprint(payload)
        if (fp == p.syncLastHash && p.syncRevision > 0L) {
            return SyncResult(true, Action.UP_TO_DATE, p.syncRevision, p.syncLastMsg.ifBlank { "Sin cambios" })
        }
        sync(app, Mode.FORCE_PUSH)
    }
}
