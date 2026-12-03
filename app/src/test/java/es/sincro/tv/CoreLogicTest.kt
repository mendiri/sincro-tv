package es.sincro.tv

import es.sincro.tv.data.AutoAssign
import es.sincro.tv.data.Channel
import es.sincro.tv.data.ChannelIndex
import es.sincro.tv.data.Countries
import es.sincro.tv.data.Follow
import es.sincro.tv.data.LiveGuide
import es.sincro.tv.data.Match
import es.sincro.tv.data.Names
import es.sincro.tv.data.Playlist
import es.sincro.tv.data.Schedule
import es.sincro.tv.data.Stations
import es.sincro.tv.data.Xtream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import java.util.Calendar
import java.util.TimeZone

class CoreLogicTest {
    private fun loadRes(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().readText()

    @Test
    fun parseaLiveGuideYFutbolEnLaTv() {
        val lg = LiveGuide.parse(loadRes("liveguide.html"), "10/11/2026")
        assertTrue("Debe leer partidos de liveguide.html", lg.isNotEmpty())
        val dedup = LiveGuide.dedupe(lg)
        assertTrue(dedup.size <= lg.size)

        val ftv = Schedule.parse(loadRes("futbolenlatv.html"))
        assertTrue("Debe leer partidos de futbolenlatv.html", ftv.isNotEmpty())

        val sts = Stations.parse(loadRes("stations_es.html"), "16")
        assertTrue("Debe leer estaciones españolas", sts.isNotEmpty())
        assertTrue(sts.all { it.country == "España" })
    }

    @Test
    fun detectaPartidoEnDirectoYProgreso() {
        val m = Match("12/11/2026", "20:00", "LaLiga", "Real Madrid", "Barcelona", listOf("M+ LaLiga"))
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Madrid")).apply {
            set(2026, Calendar.NOVEMBER, 12, 20, 45, 0)
        }
        val prog = m.liveProgress(cal)
        assertNotNull(prog)
        assertEquals(45, prog!!.second)
        assertTrue(prog.first in 0.3f..0.5f)

        val before = Calendar.getInstance(TimeZone.getTimeZone("Europe/Madrid")).apply {
            set(2026, Calendar.NOVEMBER, 12, 19, 30, 0)
        }
        assertNull(m.liveProgress(before))
    }

    @Test
    fun matchingPaisesYAutoAsignacion() {
        val list = listOf(
            Channel("ES| DAZN 1 FHD ᴿᴬᵂ", "ES| SPAIN VIP ᴿᴬᵂ", "http://x/1.ts"),
            Channel("ES| DAZN 1 ᴴᴰ", "ES| DAZN EXCLUSIVE ᴴᴰ/ᴿᴬᵂ", "http://x/2.ts"),
            Channel("ES| DAZN 1 ᴿᴬᵂ", "ES| DAZN EXCLUSIVE ᴴᴰ/ᴿᴬᵂ", "http://x/2b.ts"),
            Channel("FR| DAZN 1 FHD", "FR| SPORT", "http://x/3.ts"),
            Channel("ES| DAZN 2 FHD", "ES| DEPORTES", "http://x/4.ts"),
            Channel("UK| ITV 1 +1 HD", "UK| GENERAL", "http://x/5.ts"),
            Channel("ES| M.LALIGA 5 FHD [LIVEEVENT]", "ES| M+ LALIGA", "http://x/6.ts"),
            Channel("ES| M+ ELLAS VAMOS ᴿᴬᵂ", "ES| SPAIN VIP ᴿᴬᵂ", "http://x/7.ts"),
            Channel("ES| LALIGA TV BAR 2 [LIVEEVENT]", "ES| M+ LALIGA", "http://x/8.ts"),
            Channel("IT| SPORT ITALIA 4K", "IT| ITALY UHD/4K", "http://x/9.ts"),
            Channel("UK| BBC1 HEVC HD", "UK| GENERAL HEVC", "http://x/10.ts"),
        )
        val idx = ChannelIndex(list)
        val esMatches = AutoAssign.clearMatches(idx, "DAZN 1", "16")
        assertEquals(3, esMatches.size)
        // FHD RAW debe quedar primero y RAW por delante de HD en el mismo grupo
        assertEquals("ES| DAZN 1 FHD ᴿᴬᵂ", esMatches[0].name)
        assertEquals("ES| DAZN 1 ᴿᴬᵂ", esMatches[1].name)

        val frMatches = AutoAssign.clearMatches(idx, "DAZN 1", "18")
        assertEquals(1, frMatches.size)
        assertEquals("FR| DAZN 1 FHD", frMatches.first().name)

        assertEquals(1, AutoAssign.clearMatches(idx, "M. LaLiga 5", "16").size)
        assertEquals(1, AutoAssign.clearMatches(idx, "Ellas Vamos", "16").size)
        assertEquals(1, AutoAssign.clearMatches(idx, "La Liga TV Bar M2", "16").size)
        assertEquals(1, AutoAssign.clearMatches(idx, "Sportitalia", "17").size)
        assertEquals(1, AutoAssign.clearMatches(idx, "BBC One", "2").size)

        assertTrue(AutoAssign.isTimeshift("UK| ITV 1 +1 HD"))
        assertEquals("16", Countries.ofChannel("ES| M+ LALIGA FHD", "ES| DEPORTES"))
        assertEquals("FHD RAW", Channel("ES| DAZN 1 FHD ᴿᴬᵂ", "", "").qualityBadge())
        assertEquals("4K", Channel("ES| M+ LALIGA 4K", "", "").qualityBadge())
    }

    @Test
    fun parseaM3uYXtreamYFollow() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="ES| DEPORTES",##### DEPORTES #####
            http://srv/live/u/p/1.ts
            #EXTINF:-1 group-title="ES| DEPORTES",ES| M+ LALIGA FHD
            http://srv/live/u/p/2.ts
            #EXTINF:-1 group-title="VOD",Pelicula
            http://srv/movie/u/p/3.mkv
        """.trimIndent()
        val parsed = Playlist.parse(StringReader(m3u))
        assertEquals(1, parsed.size)
        assertEquals("ES| M+ LALIGA FHD", parsed[0].name)

        val xt = Xtream.from("http://iptv.example.com:8080/get.php?username=pepe&password=123&type=m3u_plus&output=ts")
        assertNotNull(xt)
        assertEquals("http://iptv.example.com:8080", xt!!.server)
        assertEquals("ts", xt.ext)

        val teams = Follow.parse(Follow.DEFAULT_TEAMS)
        val leagues = Follow.parse(Follow.DEFAULT_LEAGUES)
        val rm = Match("12/11/2026", "21:00", "UEFA Champions League", "Real Madrid", "Bayern", listOf("M+ Liga de Campeones"))
        assertTrue(Follow.followsTeam(teams, rm))
        assertTrue(Follow.followsLeague(leagues, rm))
        assertFalse(Names.normalize("M+ LALIGA (M54)").contains("m54"))
    }
}
