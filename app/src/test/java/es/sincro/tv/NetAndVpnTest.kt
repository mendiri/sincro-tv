package es.sincro.tv

import es.sincro.tv.net.GluetunClient
import es.sincro.tv.net.Net
import es.sincro.tv.net.ProtonCatalog
import es.sincro.tv.net.VpnController
import es.sincro.tv.player.VideoConfig
import es.sincro.tv.ui.QrCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertEquals("178.249.212.171", VpnController.extractEndpointHost(conf))
        assertEquals("Proton FR#465", Prefs.extractWgCommentName(conf))
        assertTrue(VpnController.keyReport(conf).last().contains("se lee bien"))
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
        val parsed = VpnController.buildConfig(gen)
        assertEquals("149.102.245.129:51820", parsed.peers.single().endpoint.get().toString())
        assertTrue(VpnController.keyReport(gen).last().contains("se lee bien"))
    }
}
