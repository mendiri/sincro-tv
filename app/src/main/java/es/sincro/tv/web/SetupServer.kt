package es.sincro.tv.web

import es.sincro.tv.App
import es.sincro.tv.AudioCompressorMode
import es.sincro.tv.AudioMixMode
import es.sincro.tv.BufferProfile
import es.sincro.tv.Http
import es.sincro.tv.NetworkMode
import es.sincro.tv.RadioPreset
import es.sincro.tv.Updater
import es.sincro.tv.data.AutoAssign
import es.sincro.tv.data.Channel
import es.sincro.tv.data.Countries
import es.sincro.tv.data.GuideCache
import es.sincro.tv.data.LiveGuide
import es.sincro.tv.data.Station
import es.sincro.tv.data.Stations
import es.sincro.tv.net.GluetunClient
import es.sincro.tv.net.Net
import es.sincro.tv.net.ProtonCatalog
import es.sincro.tv.net.SyncClient
import es.sincro.tv.net.VpnController
import es.sincro.tv.player.PlayerStateBus
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLDecoder

/**
 * Servidor web local v2.0 (http://IP-FIRE-TV:8080):
 * - Sirve los archivos estáticos desde assets/web/ (Ajustes, Canales y Mando en directo).
 * - API REST JSON para control en directo del reproductor, Gluetun, perfiles Proton y canales.
 * - Protección con PIN de sesión al exportar secretos (lista IPTV + claves WireGuard).
 */
class SetupServer(port: Int = PORT) : NanoHTTPD(port) {
    private val app get() = App.instance

    override fun serve(session: IHTTPSession): Response = try {
        serveInner(session)
    } catch (t: Throwable) {
        newFixedLengthResponse(
            Response.Status.INTERNAL_ERROR,
            "application/json; charset=utf-8",
            JSONObject().put("error", "${t.javaClass.simpleName}: ${t.message ?: ""}").toString(),
        )
    }

    private fun json(o: Any, status: Response.Status = Response.Status.OK) =
        newFixedLengthResponse(status, "application/json; charset=utf-8", o.toString())

    private fun asset(path: String, mime: String, cacheSec: Int = 0): Response = try {
        val ins = app.assets.open(path)
        newChunkedResponse(Response.Status.OK, mime, ins).apply {
            if (cacheSec > 0) addHeader("Cache-Control", "max-age=$cacheSec")
        }
    } catch (_: Exception) {
        newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain; charset=utf-8", "No encontrado: $path")
    }

    private fun serveInner(session: IHTTPSession): Response {
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }

        // Páginas estáticas y assets
        when (uri) {
            "/" -> return asset("web/index.html", "text/html; charset=utf-8")
            "/mando" -> return asset("web/mando.html", "text/html; charset=utf-8")
            "/canales" -> return asset("web/canales.html", "text/html; charset=utf-8")
            "/web/style.css" -> return asset("web/style.css", "text/css; charset=utf-8", 3600)
        }
        if (uri.startsWith("/fonts/") && uri.endsWith(".ttf") && !uri.contains("..")) {
            return asset(uri.removePrefix("/"), "font/ttf", 604800)
        }

        // Exportar / Importar configuración
        if (uri == "/exportar") return handleExport(session)
        if (uri == "/importar" && session.method == Method.POST) return handleImport(session)

        // API JSON
        if (uri.startsWith("/api/")) return handleApi(uri, session)

        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain; charset=utf-8", "Ruta no encontrada")
    }

    private fun handleExport(session: IHTTPSession): Response {
        val withSecrets = session.parms["secretos"] == "1"
        if (withSecrets && app.prefs.requirePinForSecrets) {
            val pin = session.parms["pin"]?.trim().orEmpty()
            if (pin != app.prefs.sessionPin) {
                return newFixedLengthResponse(
                    Response.Status.FORBIDDEN,
                    "text/plain; charset=utf-8",
                    "PIN incorrecto. Mira el PIN de 4 dígitos en «Ajustes · QR» de la tele para exportar las claves.",
                )
            }
        }
        val data = app.prefs.exportJson(withSecrets, Updater.installedName(app)).toString(2)
        return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", data).apply {
            addHeader(
                "Content-Disposition",
                "attachment; filename=\"sincro-tv-v2${if (withSecrets) "" else "-sin-claves"}.json\"",
            )
        }
    }

    private fun handleImport(session: IHTTPSession): Response {
        val msg = try {
            val done = app.prefs.importJson(JSONObject(readBodySafe(session)))
            app.notifyConfigChanged()
            "Importado: " + done.joinToString(", ").ifBlank { "nada" } + ". La tele se actualiza sola."
        } catch (e: Exception) {
            "No se ha podido importar: ${e.message ?: "el fichero no es válido"}."
        }
        return newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", msg)
    }

    private fun handleApi(uri: String, session: IHTTPSession): Response {
        val p = app.prefs
        val q = session.parms
        val body = if (session.method == Method.POST || session.method == Method.PUT || session.method == Method.DELETE) {
            readBodySafe(session)
        } else ""

        return when (uri) {
            // ---------- Configuración general ----------
            "/api/config" -> {
                if (session.method == Method.POST) saveConfig(JSONObject(body))
                else json(buildConfigJson())
            }
            "/api/sync" -> handleSync(JSONObject(body.ifBlank { "{}" }))

            // ---------- Mando en directo (/mando) ----------
            "/api/live/state" -> {
                val snap = PlayerStateBus.snapshot().toJson()
                snap.put("route", Net.activeRouteLabel(app))
                snap.put("exitCountry", Net.lastExitCountry)
                snap.put("exitIp", Net.lastExitIp)
                snap.put("hasGluetun", p.proxy.isNotBlank())
                snap.put(
                    "gluetunCountries",
                    JSONArray(ProtonCatalog.GLUETUN_COUNTRIES.map { (id, lbl) -> JSONObject().put("id", id).put("label", lbl) }),
                )
                snap.put("presets", JSONArray(RadioPreset.BUILTIN.map { JSONObject().put("id", it.id).put("name", it.name).put("url", it.url) }))
                snap.put(
                    "vpnProfiles",
                    JSONArray(p.vpnProfiles().map { JSONObject().put("id", it.id).put("name", it.name).put("active", it.id == p.activeVpnProfileId) }),
                )
                json(snap)
            }
            "/api/live/cmd" -> handleLiveCommand(JSONObject(body))

            // ---------- VPN y Gluetun ----------
            "/api/vpn/gluetun/status" -> {
                val st = GluetunClient.status(p.proxy, p.gluetunControl, p.gluetunApiKey)
                Net.updateExitInfo(st)
                val proxyMsg = if (p.proxy.isNotBlank()) Net.testProxy(p.proxy) else "No configurado"
                json(
                    JSONObject()
                        .put("controlReachable", st.controlReachable)
                        .put("vpnRunning", st.vpnRunning)
                        .put("ip", st.ip.ifBlank { Net.lastExitIp })
                        .put("country", st.country.ifBlank { Net.lastExitCountry })
                        .put("city", st.city)
                        .put("summary", st.summary())
                        .put("proxyTest", proxyMsg)
                        .put("error", st.error ?: ""),
                )
            }
            "/api/vpn/gluetun/restart" -> {
                val st = GluetunClient.restartTunnel(p.proxy, p.gluetunControl, p.gluetunApiKey)
                Net.updateExitInfo(st)
                Net.prepare(app, forceCheck = true)
                PlayerStateBus.controller?.reloadVideoForNewNetwork()
                app.notifyConfigChanged()
                json(
                    JSONObject()
                        .put("ok", st.controlReachable && st.vpnRunning)
                        .put("summary", st.summary())
                        .put("error", st.error ?: ""),
                )
            }
            "/api/vpn/gluetun/country" -> {
                val country = JSONObject(body).optString("country").trim()
                val st = GluetunClient.switchCountry(p.proxy, p.gluetunControl, p.gluetunApiKey, country)
                if (st.controlReachable && st.vpnRunning) {
                    Net.updateExitInfo(st)
                    if (p.networkMode == NetworkMode.WIREGUARD) p.networkMode = NetworkMode.GLUETUN
                    Net.prepare(app, forceCheck = true)
                    PlayerStateBus.controller?.reloadVideoForNewNetwork()
                    app.notifyConfigChanged()
                }
                json(
                    JSONObject()
                        .put("ok", st.controlReachable && st.vpnRunning)
                        .put("summary", st.summary())
                        .put("error", st.error ?: ""),
                )
            }
            "/api/vpn/gluetun/use" -> {
                p.networkMode = NetworkMode.GLUETUN
                val err = Net.prepare(app, forceCheck = true)
                PlayerStateBus.controller?.reloadVideoForNewNetwork()
                app.notifyConfigChanged()
                json(JSONObject().put("ok", err == null).put("route", Net.activeRouteLabel(app)).put("error", err ?: ""))
            }
            "/api/vpn/proton/countries" -> {
                val servers = ProtonCatalog.load(app.filesDir, q["refrescar"] == "1")
                val countries = ProtonCatalog.countries(servers)
                val cArr = JSONArray()
                countries.forEach { c ->
                    cArr.put(JSONObject().put("id", c.country).put("label", c.labelEs).put("count", c.count))
                }
                val rArr = JSONArray()
                p.recentProtonServers().forEach { s -> rArr.put(s.toJson().put("full", s.fullLabel)) }
                json(
                    JSONObject()
                        .put("hasKey", p.protonBaseConf() != null)
                        .put("total", servers.size)
                        .put("countries", cArr)
                        .put("recents", rArr),
                )
            }
            "/api/vpn/proton/servers" -> {
                val country = q["country"].orEmpty()
                val servers = ProtonCatalog.load(app.filesDir)
                val list = ProtonCatalog.serversIn(servers, country)
                val arr = JSONArray()
                list.forEach { s -> arr.put(s.toJson().put("label", s.displayName)) }
                json(JSONObject().put("servers", arr))
            }
            "/api/vpn/proton/connect" -> {
                if (p.protonBaseConf() == null) {
                    return json(JSONObject().put("ok", false).put("error", "Sube primero un fichero .conf de Proton en Ajustes para tener tu PrivateKey."))
                }
                val o = JSONObject(body)
                val srvJson = o.optJSONObject("server")
                val picked: Pair<ProtonCatalog.Server, Long> = if (srvJson != null) {
                    val s = ProtonCatalog.Server.fromJson(srvJson)
                        ?: return json(JSONObject().put("ok", false).put("error", "Servidor no válido"))
                    s to -1L
                } else {
                    val country = o.optString("country")
                    val all = ProtonCatalog.load(app.filesDir)
                    ProtonCatalog.pickFastestInCountry(all, country)
                        ?: return json(JSONObject().put("ok", false).put("error", "No hay servidores en $country"))
                }
                val (srv, ms) = picked
                p.selectProtonServer(srv)
                p.networkMode = NetworkMode.WIREGUARD
                val err = Net.prepare(app, forceCheck = true)
                if (err == null) PlayerStateBus.controller?.reloadVideoForNewNetwork()
                app.notifyConfigChanged()
                json(
                    JSONObject()
                        .put("ok", err == null)
                        .put("label", srv.fullLabel)
                        .put("ms", ms)
                        .put("error", err ?: ""),
                )
            }
            "/api/vpn/profiles" -> {
                if (session.method == Method.POST) {
                    val o = JSONObject(body)
                    val conf = o.optString("conf")
                    val report = VpnController.keyReport(conf)
                    val prof = p.addOrUpdateVpnProfile(o.optString("name"), o.optString("country"), conf, o.optString("id").ifBlank { null })
                    app.notifyConfigChanged()
                    json(JSONObject().put("ok", true).put("id", prof.id).put("name", prof.name).put("report", report.joinToString(" ")))
                } else {
                    json(buildProfilesJson())
                }
            }
            "/api/vpn/profiles/select" -> {
                val id = JSONObject(body).optString("id")
                val prof = p.selectVpnProfile(id)
                if (prof != null) {
                    p.networkMode = NetworkMode.WIREGUARD
                    val err = Net.prepare(app, forceCheck = true)
                    PlayerStateBus.controller?.reloadVideoForNewNetwork()
                    app.notifyConfigChanged()
                    json(JSONObject().put("ok", err == null).put("name", prof.name).put("error", err ?: ""))
                } else {
                    json(JSONObject().put("ok", false).put("error", "Perfil no encontrado"), Response.Status.NOT_FOUND)
                }
            }
            "/api/vpn/profiles/delete" -> {
                val id = JSONObject(body).optString("id")
                p.deleteVpnProfile(id)
                app.notifyConfigChanged()
                json(JSONObject().put("ok", true))
            }
            "/api/vpn/profiles/ping" -> {
                val arr = JSONArray()
                for (prof in p.vpnProfiles()) {
                    val ms = VpnController.measureLatencyMs(prof.conf)
                    arr.put(JSONObject().put("id", prof.id).put("name", prof.name).put("ms", ms))
                }
                json(JSONObject().put("results", arr))
            }

            // ---------- Canales y emparejamiento ----------
            "/api/estaciones" -> {
                val list = stations(q["refrescar"] == "1")
                val a = JSONArray()
                for (st in list) {
                    a.put(JSONObject().put("r", st.ref).put("n", st.name).put("c", st.country).put("l", st.logo).put("k", p.mappings(st.ref).size))
                }
                json(JSONObject().put("lista", a))
            }
            "/api/asignados" -> json(JSONObject().put("lista", JSONArray(p.mappings(q["s"].orEmpty()).map { chJson(it) })))
            "/api/sugerir" -> {
                ensurePlaylist()
                val st = q["n"].orEmpty()
                val cid = Countries.ofStationName(st) ?: Countries.idOfName(q["c"].orEmpty())
                val idx = app.playlist.index()
                json(
                    JSONObject().put(
                        "lista",
                        JSONArray(
                            idx.rank(st, 30, countryId = cid).map { (c, sc) ->
                                chJson(c).put("p", sc).put(
                                    "otro",
                                    cid != null && (Countries.channelIs(c.name, c.group, cid) == false || Countries.mentionsOtherCountry(c.name, cid)),
                                )
                            },
                        ),
                    ),
                )
            }
            "/api/buscar" -> {
                ensurePlaylist()
                json(JSONObject().put("lista", JSONArray(app.playlist.search(q["q"].orEmpty(), 150).map { chJson(it) })))
            }
            "/api/asignar" -> {
                val o = JSONObject(body)
                val a = o.getJSONArray("canales")
                val list = (0 until a.length()).map { a.getJSONObject(it) }.map { Channel(it.getString("n"), it.optString("g"), it.getString("u")) }
                p.setMappings(o.getString("s"), list)
                app.scheduleSyncPush()
                json(JSONObject().put("ok", true).put("k", list.size))
            }
            "/api/autoasignar" -> {
                AutoAssign.start { stations(false) }
                json(progress())
            }
            "/api/progreso" -> json(progress())
            "/api/borrartodo" -> {
                p.clearMappings()
                app.scheduleSyncPush()
                json(JSONObject().put("ok", true))
            }
            "/api/limpiar" -> {
                var removed = 0
                var touched = 0
                val fixes = LinkedHashMap<String, List<Channel>>()
                for (st in stations(false)) {
                    val cid = Stations.countryOf(st) ?: continue
                    val cur = p.mappings(st.ref)
                    if (cur.isEmpty()) continue
                    val keep = cur.filter { c -> Countries.channelIs(c.name, c.group, cid) != false }
                    if (keep.size != cur.size) { removed += cur.size - keep.size; touched++; fixes[st.ref] = keep }
                }
                for ((n, l) in fixes) p.setMappings(n, l)
                if (removed > 0) app.scheduleSyncPush()
                json(JSONObject().put("ok", true).put("quitados", removed).put("canales", touched))
            }

            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", """{"error":"No existe"}""")
        }
    }

    private fun handleSync(o: JSONObject): Response {
        val p = app.prefs
        if (o.has("syncUrl")) {
            val raw = o.optString("syncUrl").trim()
            val norm = SyncClient.normalizeBaseUrl(raw).orEmpty()
            if (norm != p.syncUrl) {
                p.syncUrl = norm
                if (norm.isBlank()) {
                    p.syncRevision = 0L
                    p.syncLastHash = ""
                    p.syncLastMsg = ""
                }
            }
        }
        if (o.optBoolean("clearSyncToken", false)) {
            p.syncToken = ""
        } else {
            o.optString("syncToken").trim().takeIf { it.isNotEmpty() }?.let { p.syncToken = it }
        }
        val mode = when (o.optString("action").lowercase()) {
            "pull" -> SyncClient.Mode.FORCE_PULL
            "push" -> SyncClient.Mode.FORCE_PUSH
            else -> SyncClient.Mode.AUTO
        }
        val res = SyncClient.sync(app, mode)
        if (res.action == SyncClient.Action.PULLED) {
            app.notifyConfigChanged(pushSync = false)
        }
        return json(
            JSONObject()
                .put("ok", res.ok)
                .put("action", res.action.name.lowercase())
                .put("revision", res.revision)
                .put("message", res.message),
        )
    }

    private fun handleLiveCommand(o: JSONObject): Response {
        val ctrl = PlayerStateBus.controller
        val cmd = o.optString("cmd")
        when (cmd) {
            "delayDelta" -> {
                val d = o.optDouble("value", 0.0).toFloat()
                if (ctrl != null) ctrl.adjustDelay(d) else {
                    app.prefs.delay = (app.prefs.delay + d).coerceIn(0f, 145f)
                    app.radio.setDelay(app.prefs.delay)
                }
                app.scheduleSyncPush()
            }
            "delaySet" -> {
                val v = o.optDouble("value", 30.0).toFloat()
                if (ctrl != null) ctrl.setDelayExact(v) else {
                    app.prefs.delay = v.coerceIn(0f, 145f)
                    app.radio.setDelay(app.prefs.delay)
                }
                app.scheduleSyncPush()
            }
            "sync" -> ctrl?.syncTap()
            "audioMix" -> {
                val m = AudioMixMode.fromId(o.optString("value"))
                if (ctrl != null) ctrl.setAudioMix(m) else app.prefs.audioMixMode = m
                app.scheduleSyncPush()
            }
            "audioCompressor" -> {
                val cm = AudioCompressorMode.fromId(o.optString("value"))
                if (ctrl != null) {
                    ctrl.setAudioCompressor(cm)
                } else {
                    app.prefs.audioCompressor = cm
                    app.radio.setCompressor(cm)
                    app.scheduleSyncPush()
                }
            }
            "channel" -> ctrl?.selectChannel(o.optInt("index", 0))
            "audioTrack" -> ctrl?.selectAudioTrack(o.optString("id"))
            "radio" -> {
                val name = o.optString("name")
                val url = o.optString("url")
                if (url.isNotBlank()) {
                    if (ctrl != null) ctrl.switchRadio(name, url) else {
                        app.prefs.radioName = name; app.prefs.radioUrl = url
                    }
                    app.scheduleSyncPush()
                }
            }
            "buffer" -> {
                val bp = BufferProfile.fromId(o.optString("value"))
                if (ctrl != null) ctrl.setBufferProfile(bp) else app.prefs.bufferProfile = bp
                app.scheduleSyncPush()
            }
            "toggleAfr" -> {
                if (ctrl != null) ctrl.toggleAfr() else app.prefs.autoFrameRate = !app.prefs.autoFrameRate
                app.scheduleSyncPush()
            }
            "toggleStats" -> {
                if (ctrl != null) ctrl.toggleStats() else app.prefs.showStats = !app.prefs.showStats
                app.scheduleSyncPush()
            }
            else -> return json(JSONObject().put("ok", false).put("error", "Comando desconocido: $cmd"), Response.Status.BAD_REQUEST)
        }
        return json(JSONObject().put("ok", true).put("state", PlayerStateBus.snapshot().toJson()))
    }

    private fun buildConfigJson(): JSONObject {
        val p = app.prefs
        val sportsKnown = (p.knownSports.split(',') + p.sports.split(',') + listOf("Fútbol"))
            .map { it.trim() }.filter { it.isNotBlank() }
            .map { LiveGuide.normalizeSportName(it) }
            .distinct().sorted()
        val countriesArr = JSONArray()
        LiveGuide.COUNTRIES.forEach { (id, name) -> countriesArr.put(JSONObject().put("id", id).put("name", name)) }
        val presetsArr = JSONArray()
        RadioPreset.BUILTIN.forEach { presetsArr.put(JSONObject().put("id", it.id).put("name", it.name).put("url", it.url)) }

        return JSONObject()
            .put("version", Updater.installedName(app))
            .put("hasM3u", p.m3u.isNotBlank())
            .put("channelCount", app.playlist.count())
            .put("mappingCount", p.mappingCount())
            .put("networkMode", p.networkMode.id)
            .put("proxy", p.proxy)
            .put("gluetunControl", p.gluetunControl)
            .put("hasGluetunApiKey", p.gluetunApiKey.isNotBlank())
            .put("syncUrl", p.syncUrl)
            .put("hasSyncToken", p.syncToken.isNotBlank())
            .put("syncRevision", p.syncRevision)
            .put("syncLastAt", p.syncLastAt)
            .put("syncLastMsg", p.syncLastMsg)
            .put(
                "gluetunCountries",
                JSONArray(ProtonCatalog.GLUETUN_COUNTRIES.map { (id, lbl) -> JSONObject().put("id", id).put("label", lbl) }),
            )
            .put("routeLabel", Net.activeRouteLabel(app))
            .put("vpnReport", VpnController.keyReport(p.wg).joinToString(" "))
            .put("vpnProfiles", buildProfilesJson().getJSONArray("profiles"))
            .put("bufferProfile", p.bufferProfile.id)
            .put("autoFrameRate", p.autoFrameRate)
            .put("showStats", p.showStats)
            .put("audioMixMode", p.audioMixMode.id)
            .put("ambientVolume", (p.ambientVolume * 100).toInt())
            .put("audioCompressor", p.audioCompressor.id)
            .put("autoAdjust", p.autoAdjust)
            .put("delay", p.delay.toDouble())
            .put("radioName", p.radioName)
            .put("radioUrl", p.radioUrl)
            .put("radioPresets", presetsArr)
            .put("onlyTeams", p.onlyTeams)
            .put("leagues", p.leagues)
            .put("team", p.team)
            .put("sportsSelected", JSONArray(p.sports.split(',').map { it.trim() }.filter { it.isNotBlank() }.map { LiveGuide.normalizeSportName(it) }.distinct()))
            .put("sportsKnown", JSONArray(sportsKnown))
            .put("countriesSelected", JSONArray(p.countries.split(',').map { it.trim() }.filter { it.isNotBlank() }))
            .put("countriesAll", countriesArr)
            .put("guide", p.guide)
            .put("requirePinForSecrets", p.requirePinForSecrets)
    }

    private fun buildProfilesJson(): JSONObject {
        val p = app.prefs
        val arr = JSONArray()
        for (pr in p.vpnProfiles()) {
            arr.put(
                JSONObject()
                    .put("id", pr.id)
                    .put("name", pr.name)
                    .put("country", pr.country)
                    .put("endpoint", VpnController.extractEndpointHost(pr.conf) ?: "")
                    .put("active", pr.id == p.activeVpnProfileId),
            )
        }
        return JSONObject().put("profiles", arr)
    }

    private fun saveConfig(o: JSONObject): Response {
        val p = app.prefs
        val notes = mutableListOf<String>()

        o.optString("m3u").trim().takeIf { it.isNotEmpty() }?.let { p.m3u = it; notes += "Lista M3U actualizada." }
        val srv = o.optString("xsrv").trim().trimEnd('/')
        val usr = o.optString("xusr").trim()
        val pwd = o.optString("xpwd").trim()
        if (srv.isNotEmpty() && usr.isNotEmpty() && pwd.isNotEmpty()) {
            val base = if (srv.startsWith("http", true)) srv else "http://$srv"
            p.m3u = "$base/get.php?username=${java.net.URLEncoder.encode(usr, "UTF-8")}" +
                "&password=${java.net.URLEncoder.encode(pwd, "UTF-8")}&type=m3u_plus&output=ts"
            notes += "Credenciales Xtream guardadas."
        }

        if (o.has("networkMode")) p.networkMode = NetworkMode.fromId(o.optString("networkMode"))
        if (o.has("proxy")) p.proxy = o.optString("proxy").trim()
        if (o.has("gluetunControl")) p.gluetunControl = o.optString("gluetunControl").trim()
        if (o.optBoolean("clearGluetunApiKey", false)) {
            p.gluetunApiKey = ""
            notes += "Clave API de Gluetun eliminada."
        } else {
            o.optString("gluetunApiKey").trim().takeIf { it.isNotEmpty() }?.let { p.gluetunApiKey = it }
        }

        var syncUrlChanged = false
        if (o.has("syncUrl")) {
            val norm = SyncClient.normalizeBaseUrl(o.optString("syncUrl")).orEmpty()
            if (norm != p.syncUrl) {
                p.syncUrl = norm
                syncUrlChanged = norm.isNotBlank()
                if (norm.isBlank()) {
                    p.syncRevision = 0L
                    p.syncLastHash = ""
                    p.syncLastMsg = ""
                    notes += "Sincronización con Raspberry desactivada."
                }
            }
        }
        if (o.optBoolean("clearSyncToken", false)) {
            p.syncToken = ""
            notes += "Token de sincronización eliminado."
        } else {
            o.optString("syncToken").trim().takeIf { it.isNotEmpty() }?.let { p.syncToken = it }
        }

        if (o.has("bufferProfile")) p.bufferProfile = BufferProfile.fromId(o.optString("bufferProfile"))
        if (o.has("autoFrameRate")) p.autoFrameRate = o.optBoolean("autoFrameRate", true)
        if (o.has("showStats")) p.showStats = o.optBoolean("showStats", false)
        if (o.has("audioMixMode")) p.audioMixMode = AudioMixMode.fromId(o.optString("audioMixMode"))
        if (o.has("ambientVolume")) p.ambientVolume = (o.optInt("ambientVolume", 18) / 100f)
        if (o.has("audioCompressor")) {
            val cm = AudioCompressorMode.fromId(o.optString("audioCompressor"))
            p.audioCompressor = cm
            app.radio.setCompressor(cm)
            PlayerStateBus.controller?.setAudioCompressor(cm)
        }
        if (o.has("autoAdjust")) p.autoAdjust = o.optBoolean("autoAdjust", true)
        if (o.has("requirePinForSecrets")) p.requirePinForSecrets = o.optBoolean("requirePinForSecrets", true)

        o.optString("radioName").trim().takeIf { it.isNotEmpty() }?.let { p.radioName = it }
        o.optString("radioUrl").trim().takeIf { it.isNotEmpty() }?.let { p.radioUrl = it }

        if (o.has("onlyTeams")) p.onlyTeams = o.optBoolean("onlyTeams", true)
        if (o.has("leagues")) p.leagues = o.optString("leagues").trim()
        if (o.has("team")) p.team = o.optString("team").trim()
        if (o.has("sports")) {
            val arr = o.optJSONArray("sports")
            if (arr != null) p.sports = (0 until arr.length()).map { arr.getString(it) }.joinToString(",")
        }
        if (o.has("countries")) {
            val arr = o.optJSONArray("countries")
            if (arr != null && arr.length() > 0) p.countries = (0 until arr.length()).map { arr.getString(it) }.joinToString(",")
        }
        val g = o.optString("guide")
        if (g == "liveguide" || g == "futbolenlatv") p.guide = g

        val wgRaw = o.optString("wg").trim()
        if (wgRaw.isNotEmpty()) {
            val name = o.optString("wgName").trim()
            p.addOrUpdateVpnProfile(name, "", wgRaw)
            notes += "VPN: " + VpnController.keyReport(wgRaw).joinToString(" ")
        }
        if (o.optBoolean("clearMaps", false)) {
            p.clearMappings()
            notes += "Asignaciones de canales borradas."
        }

        if (p.proxy.isNotBlank()) notes += "Raspberry: " + Net.testProxy(p.proxy)
        if (p.radioUrl.isNotBlank()) notes += "Emisora: " + testRadio(p.radioUrl)

        var syncedAlready = false
        if (p.syncUrl.isNotBlank()) {
            val syncMode = if (syncUrlChanged || p.syncRevision == 0L) SyncClient.Mode.AUTO else SyncClient.Mode.FORCE_PUSH
            val sr = SyncClient.sync(app, syncMode)
            notes += "Sync Raspberry: ${sr.message}"
            syncedAlready = sr.ok
        }

        app.notifyConfigChanged(pushSync = !syncedAlready)
        return json(JSONObject().put("ok", true).put("message", (listOf("Guardado. La tele se actualiza sola.") + notes).joinToString("\n\n")))
    }

    private fun testRadio(url: String): String = try {
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", Http.UA).build()
        Http.client.newBuilder().readTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()
            .newCall(req).execute().use { r ->
                val type = r.header("Content-Type").orEmpty()
                if (!r.isSuccessful) return@use "error HTTP ${r.code}."
                val buf = ByteArray(4096)
                val n = r.body!!.byteStream().read(buf)
                when {
                    n <= 0 -> "conecta pero no envía audio."
                    type.contains("audio", true) || type.contains("mpeg", true) || type.contains("aac", true) -> "responde bien ($type)."
                    type.contains("mpegurl", true) || String(buf, 0, n).contains("#EXTM3U") -> "responde HLS ($type)."
                    type.contains("html", true) -> "devuelve una página web, no un stream de audio."
                    else -> "responde ($type)."
                }
            }
    } catch (e: Exception) {
        "no conecta (${e.message ?: e.javaClass.simpleName})."
    }

    private fun chJson(c: Channel) = JSONObject().put("n", c.name).put("g", c.group).put("u", c.url).put("q", c.qualityBadge() ?: "")

    private fun ensurePlaylist() {
        if (app.playlist.isEmpty()) app.playlist.ensureLoaded(app.prefs.m3u)
    }

    private fun stations(force: Boolean): List<Station> {
        val guideNames = (GuideCache.load(app.filesDir) ?: emptyList())
            .flatMap { m -> m.channels.mapIndexed { i, n -> n to m.channelIds.getOrElse(i) { "" } } }.distinct()
        val countries = app.prefs.countries.split(',').map { it.trim() }.filter { it.isNotBlank() }
        return Stations.all(app.filesDir, countries, guideNames, force)
    }

    private fun progress() = JSONObject()
        .put("corriendo", AutoAssign.running)
        .put("hechos", AutoAssign.done)
        .put("total", AutoAssign.total)
        .put("asignados", AutoAssign.assigned)
        .put("error", AutoAssign.error ?: "")

    companion object {
        const val PORT = 8080
        private const val MAX_BODY = 4 * 1024 * 1024 // 4 MB máx para backups grandes

        /** Lee el cuerpo de forma segura soportando Content-Length y transferencias sin cabecera explícita. */
        fun readBodySafe(s: IHTTPSession): String {
            val len = s.headers["content-length"]?.toIntOrNull()
            if (len != null) {
                if (len <= 0) return ""
                require(len <= MAX_BODY) { "Petición demasiado grande" }
                val buf = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = s.inputStream.read(buf, read, len - read)
                    if (n < 0) break
                    read += n
                }
                return String(buf, 0, read, Charsets.UTF_8)
            }
            // Fallback para chunked / sin content-length
            val out = ByteArrayOutputStream()
            val tmp = ByteArray(8192)
            while (out.size() < MAX_BODY) {
                val n = s.inputStream.read(tmp, 0, minOf(tmp.size, MAX_BODY - out.size()))
                if (n <= 0) break
                out.write(tmp, 0, n)
            }
            return out.toString("UTF-8")
        }

        fun decodeForm(body: String): Map<String, String> = body.split('&').filter { it.contains('=') }.associate {
            val (k, v) = it.split('=', limit = 2)
            runCatching { URLDecoder.decode(k, "UTF-8") }.getOrDefault(k) to
                runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
        }
    }
}
