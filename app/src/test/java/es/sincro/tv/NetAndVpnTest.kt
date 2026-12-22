package es.sincro.tv

import es.sincro.tv.net.GluetunClient
import es.sincro.tv.net.Net
import es.sincro.tv.net.ProtonCatalog
import es.sincro.tv.net.SyncClient
import es.sincro.tv.net.VpnController
import es.sincro.tv.player.StreamWatchdog
import es.sincro.tv.player.VideoConfig
import es.sincro.tv.ui.QrCode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import es.sincro.tv.web.SetupServer
import fi.iki.elonen.NanoHTTPD
import java.io.File

class NetAndVpnTest {
    @Test
    fun direccionDelProxyYControlGluetun() {
        assertEquals("192.168.0.12" to 8888, Net.parse("192.168.0.12:8888"))
        assertEquals("192.168.0.12" to 8888, Net.parse("http://192.168.0.12:8888/"))
        assertEquals("192.168.0.12" to 8888, Net.parse("192.168.0.12"))
        assertEquals("raspberry.local" to 3128, Net.parse("raspberry.local:3128"))
        assertNull(Net.parse(""))
        assertNull(Net.parse("192.168.0.12:99999"))

        assertEquals("http://192.168.0.12:8000", GluetunClient.resolveControlBase("192.168.0.12:8888"))
        assertEquals("http://192.168.0.12:8123", GluetunClient.resolveControlBase("192.168.0.12:8888", "192.168.0.12:8123"))
        assertFalse(Net.reachable("127.0.0.1:1", timeoutMs = 400))
    }

    @Test
    fun aceptaYValidaProtonConf() {
        val conf = """
            [Interface]
            # Key for SincroTV
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.2.0.2/32, 2a07:b944::2:2/128
            DNS = 10.2.0.1, 2a07:b944::2:1

            [Peer]
            # FR#465
            PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 178.249.212.171:51820
            PersistentKeepalive = 25
        """.trimIndent()
        val cfg = VpnController.buildConfig(conf)
        assertEquals(2, cfg.`interface`.addresses.size)
        assertEquals(1280, cfg.`interface`.mtu.orElse(-1))
        assertEquals("178.249.212.171", VpnController.extractEndpointHost(conf))
        assertEquals("Proton FR#465", Prefs.extractWgCommentName(conf))
        assertTrue(VpnController.keyReport(conf).last().contains("se lee bien"))

        // Si ya trae MTU explícita, debe respetarla
        val withMtu = conf.replace("DNS = ", "MTU = 1360\nDNS = ")
        assertEquals(1360, VpnController.buildConfig(withMtu).`interface`.mtu.orElse(-1))
    }

    @Test
    fun variantesVideoPriorizanExtensionPreferida() {
        val vTs = VideoConfig.variantsOf("http://iptv.test:8080/live/u/p/12345.m3u8", preferredExt = "ts")
        assertTrue(vTs.first().endsWith("/12345.ts"))
        assertTrue(vTs.size <= 5)

        val vHls = VideoConfig.variantsOf("http://iptv.test:8080/u/p/12345", preferredExt = "m3u8")
        assertTrue(vHls.first().endsWith("/12345.m3u8"))
    }

    @Test
    fun generaMatrizQrValida() {
        val m = QrCode.encode("http://192.168.0.25:8080/mando")
        assertTrue(m.size >= 25)
        // Esquina superior izquierda del finder pattern (7x7 borde negro)
        assertTrue(m[0, 0])
        assertTrue(m[6, 0])
        assertTrue(m[0, 6])
        assertTrue(m[3, 3])
        assertFalse(m[1, 1])
    }

    @Test
    fun catalogoProtonParseaYGeneraWireGuardValido() {
        val sample = """
            {"version":4,"servers":[
              {"vpn":"openvpn","country":"France","city":"Paris","server_name":"FR#1","ips":["1.1.1.1"]},
              {"vpn":"wireguard","country":"France","city":"Marseille","server_name":"FR#184","wgpubkey":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA=","stream":true,"ips":["149.102.245.129","2a02::10"]},
              {"vpn":"wireguard","country":"Afghanistan","city":"Kabul","server_name":"AF#1","wgpubkey":"CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCA=","stream":false,"ips":["79.135.105.1"]}
            ]}
        """.trimIndent()
        val list = ProtonCatalog.parseRawGluetunJson(sample)
        assertEquals(2, list.size)
        val countries = ProtonCatalog.countries(list)
        // Francia debe ir por delante de Afganistán por prioridad europea
        assertEquals("France", countries.first().country)
        assertEquals("Francia", countries.first().labelEs)

        val baseConf = """
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.2.0.2/32
            DNS = 10.2.0.1
            [Peer]
            PublicKey = DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDA=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 1.2.3.4:51820
        """.trimIndent()
        val gen = ProtonCatalog.buildConfFor(baseConf, list.first())
        assertTrue("Debe incluir MTU = 1280", gen.contains("MTU = 1280"))
        val parsed = VpnController.buildConfig(gen)
        assertEquals(1280, parsed.`interface`.mtu.orElse(-1))
        assertEquals("149.102.245.129:51820", parsed.peers.single().endpoint.get().toString())
        assertTrue(VpnController.keyReport(gen).last().contains("se lee bien"))
    }

    @Test
    fun gluetunPatchPaisConservaEstructuraValida() {
        val patch = GluetunClient.buildCountryPatchJson("Germany")
        val sel = patch.getJSONObject("provider").getJSONObject("server_selection")
        assertEquals("Germany", sel.getJSONArray("countries").getString(0))
        assertEquals(0, sel.getJSONArray("cities").length())
        assertEquals(0, sel.getJSONArray("hostnames").length())
        assertEquals(0, sel.getJSONArray("names").length())
    }

    @Test
    fun watchdogDetectaImagenCongeladaYBufferAtascado() {
        val wd = StreamWatchdog(frozenTimeoutMs = 10_000L, bufferingTimeoutMs = 16_000L)
        // Reproducción normal avanzando posición y frames
        assertNull(wd.check(1_000L, isReady = true, isBuffering = false, playWhenReady = true, positionMs = 1000L, renderedFrames = 50L))
        assertNull(wd.check(5_000L, isReady = true, isBuffering = false, playWhenReady = true, positionMs = 5000L, renderedFrames = 250L))
        // Se congela en posición 5000 y 250 frames durante 10 s
        assertNull(wd.check(10_000L, isReady = true, isBuffering = false, playWhenReady = true, positionMs = 5000L, renderedFrames = 250L))
        val frozenReason = wd.check(15_000L, isReady = true, isBuffering = false, playWhenReady = true, positionMs = 5000L, renderedFrames = 250L)
        assertNotNull(frozenReason)
        assertTrue(frozenReason!!.contains("congelada"))

        // En pausa nunca dispara
        assertNull(wd.check(30_000L, isReady = true, isBuffering = false, playWhenReady = false, positionMs = 5000L, renderedFrames = 250L))

        // Buffer atascado durante 16 s
        assertNull(wd.check(40_000L, isReady = false, isBuffering = true, playWhenReady = true, positionMs = 5000L, renderedFrames = 250L))
        val bufReason = wd.check(56_500L, isReady = false, isBuffering = true, playWhenReady = true, positionMs = 5000L, renderedFrames = 250L)
        assertNotNull(bufReason)
        assertTrue(bufReason!!.contains("buffer"))
    }

    @Test
    fun assetsWebNoUsanJsonStringifyEnOnclick() {
        val webDir = listOf(File("src/main/assets/web"), File("app/src/main/assets/web")).first { it.isDirectory }
        val files = listOf("index.html", "mando.html", "canales.html")
        val brokenPattern = Regex("""onclick\s*=\s*"[^"]*JSON\.stringify""")
        for (name in files) {
            val content = File(webDir, name).readText()
            assertFalse("$name no debe usar JSON.stringify dentro de onclick=\"...\"", brokenPattern.containsMatchIn(content))
        }
    }

    @Test
    fun syncClientNormalizaUrlsYHuellaEstable() {
        assertEquals("http://192.168.0.12:8085", SyncClient.normalizeBaseUrl("192.168.0.12"))
        assertEquals("http://192.168.0.12:8085", SyncClient.normalizeBaseUrl("192.168.0.12:8085/"))
        assertEquals("http://192.168.0.12:8085", SyncClient.normalizeBaseUrl("http://192.168.0.12:8085/config"))
        assertEquals("https://sync.casa.lan:9000", SyncClient.normalizeBaseUrl("https://sync.casa.lan:9000/health"))
        assertNull(SyncClient.normalizeBaseUrl("   "))

        val a = JSONObject(
            """{"app":"sincro-tv","version":"3.1.0","ajustes":{"proxy":"192.168.0.12:8888","delay":30.0,"syncUrl":"http://192.168.0.12:8085"},"asignaciones":{"#1":[]}}""",
        )
        val b = JSONObject(
            """{"asignaciones":{"#1":[]},"ajustes":{"delay":30.0,"syncUrl":"192.168.0.12:8085","proxy":"192.168.0.12:8888"},"version":"3.2.0","app":"sincro-tv"}""",
        )
        val c = JSONObject(
            """{"app":"sincro-tv","version":"3.1.0","ajustes":{"proxy":"192.168.0.12:8888","delay":32.5},"asignaciones":{"#1":[]}}""",
        )
        assertEquals(SyncClient.buildFingerprint(a), SyncClient.buildFingerprint(b))
        assertNotEquals(SyncClient.buildFingerprint(a), SyncClient.buildFingerprint(c))
    }

    @Test
    fun syncClientPushYFetchContraServidorHttpLocal() {
        var storedPayload: JSONObject? = null
        var rev = 0L
        var lastToken = ""
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                lastToken = session.headers["x-sync-token"] ?: ""
                val resp = if (session.method == Method.PUT) {
                    val body = JSONObject(SetupServer.readBodySafe(session))
                    storedPayload = body.getJSONObject("payload")
                    rev++
                    JSONObject().put("ok", true).put("hasConfig", true).put("revision", rev).put("device", body.optString("device"))
                } else {
                    JSONObject()
                        .put("ok", true)
                        .put("hasConfig", storedPayload != null)
                        .put("revision", rev)
                        .put("payload", storedPayload ?: JSONObject.NULL)
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", resp.toString())
            }
        }
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        try {
            val base = "http://127.0.0.1:${server.listeningPort}"
            val empty = SyncClient.fetch(base, "sec123")
            assertTrue(empty.ok)
            assertFalse(empty.hasConfig)
            assertEquals("sec123", lastToken)

            val payload = JSONObject().put("app", "sincro-tv").put("ajustes", JSONObject().put("proxy", "192.168.0.12:8888"))
            val pushed = SyncClient.push(base, "sec123", payload, "FireTV-1")
            assertTrue(pushed.ok)
            assertEquals(1L, pushed.revision)

            val fetched = SyncClient.fetch(base, "sec123")
            assertTrue(fetched.ok)
            assertTrue(fetched.hasConfig)
            assertEquals(1L, fetched.revision)
            assertEquals("192.168.0.12:8888", fetched.payload?.getJSONObject("ajustes")?.getString("proxy"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun webClientUsaProxyDeGluetunYNoFallaSinApp() {
        val direct = Net.proxyFor(viaProxy = false, proxySpec = "192.168.0.12:8888")
        assertEquals(java.net.Proxy.NO_PROXY, direct)

        val gluetun = Net.proxyFor(viaProxy = true, proxySpec = "192.168.0.12:8888")
        assertEquals(java.net.Proxy.Type.HTTP, gluetun.type())
        val addr = gluetun.address() as java.net.InetSocketAddress
        assertEquals("192.168.0.12", addr.hostString)
        assertEquals(8888, addr.port)

        // En entorno de tests sin App.instance no debe lanzar excepción
        val client = Net.webClient(connectTimeoutSec = 7L, readTimeoutSec = 15L)
        assertEquals(7_000, client.connectTimeoutMillis)
        assertEquals(15_000, client.readTimeoutMillis)
    }

    @Test
    fun wireguardEnsureKeepaliveInsertaYRespetaExistente() {
        val noKa = """
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            [Peer]
            PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
            Endpoint = 1.2.3.4:51820
        """.trimIndent()
        val withKa = VpnController.ensureKeepalive(noKa)
        assertTrue(withKa.contains("PersistentKeepalive = 25"))

        val customKa = noKa + "\nPersistentKeepalive = 15"
        assertEquals(customKa, VpnController.ensureKeepalive(customKa))
    }
}
