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
import es.sincro.tv.data.TeamLogos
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

    @Test
    fun liveGuideCookiesFijanZonaHorariaLocal() {
        val madrid = LiveGuide.buildPinnedCookies(listOf("16", "2"), TimeZone.getTimeZone("Europe/Madrid"))
        assertEquals("1", madrid["user_time_zone_id"])
        assertEquals("Europe%2FMadrid", madrid["user_time_zone"])
        assertEquals("0", madrid["time_format_12"])
        assertEquals("16%2C2", madrid["mycountries"])
        assertEquals("3", madrid["lang"])
        assertEquals("3", madrid["loc_lang"])

        val canary = LiveGuide.buildPinnedCookies(listOf("16"), TimeZone.getTimeZone("Atlantic/Canary"))
        assertEquals("1", canary["user_time_zone_id"])
        assertEquals("Atlantic%2FCanary", canary["user_time_zone"])
        assertEquals("3", canary["lang"])
        assertEquals("3", canary["loc_lang"])
    }

    @Test
    fun deportesExtranjerosSeNormalizanYCasenConLoQueSigo() {
        assertEquals("Fútbol", LiveGuide.normalizeSportName("Futebol"))
        assertEquals("Fútbol", LiveGuide.normalizeSportName("Fußball"))
        assertEquals("Fútbol", LiveGuide.normalizeSportName("Calcio"))
        assertEquals("Fútbol", LiveGuide.normalizeSportName("Voetbal"))
        assertEquals("Baloncesto", LiveGuide.normalizeSportName("Basquetebol"))
        assertEquals("Baloncesto", LiveGuide.normalizeSportName("Basket"))
        assertEquals("Baloncesto", LiveGuide.normalizeSportName("Pallacanestro"))
        assertEquals("Balonmano", LiveGuide.normalizeSportName("Andebol"))
        assertEquals("Atletismo", LiveGuide.normalizeSportName("Athlétisme"))
        assertEquals("Tenis", LiveGuide.normalizeSportName("Ténis"))

        val leagues = Follow.parse(Follow.DEFAULT_LEAGUES)
        val ptFootball = Match("21/12/2026", "21:00", "La Liga EA Sports", "Athletic Bilbao", "Real Betis", listOf("DAZN Laliga"), sport = "Futebol")
        val ptBasket = Match("22/12/2026", "17:50", "Euroleague", "Besiktas", "Fenerbahce", listOf("beIN Sports 4"), sport = "Basquetebol")
        val ptHandball = Match("22/12/2026", "20:00", "Champions League", "Barça", "Kiel", listOf("DAZN"), sport = "Andebol")
        assertTrue("Futebol portugués debe coincidir con Fútbol: LaLiga EA Sports", Follow.followsLeague(leagues, ptFootball))
        assertTrue("Basquetebol portugués debe coincidir con Baloncesto: Euroleague", Follow.followsLeague(leagues, ptBasket))
        assertTrue("Andebol portugués debe coincidir con Balonmano: Champions League", Follow.followsLeague(leagues, ptHandball))
    }

    @Test
    fun parseaPortadaNuevaStgMatch() {
        val html = """
            <section class="stg-schedule-group" data-day="2026-12-09">
              <div class="stg-match" data-league="UEFA Champions League">
                <div class="stg-match-time"><time datetime="2026-12-09T21:00:00+01:00">21:00</time></div>
                <div class="stg-match-sport">Football</div>
                <div class="stg-match-competition">UEFA Champions League</div>
                <a class="stg-match-event-link" href="/es/partido/1">Real Madrid - Arsenal</a>
                <div class="stg-match-stations">
                  <span class="stg-station" title="M+ Liga de Campeones · España">
                    <img src="/images/tvm-station-4152.png" alt="M+ Liga de Campeones">
                  </span>
                  <span class="stg-station" title="TNT Sports 1 · Reino Unido">
                    <picture>
                      <source srcset="/images/tvm-station-7781.png">
                      <img src="/images/fallback.png" alt="TNT Sports 1">
                    </picture>
                  </span>
                </div>
              </div>
            </section>
        """.trimIndent()
        val list = LiveGuide.parse(html, "09/12/2026")
        assertEquals(1, list.size)
        val m = list.first()
        assertEquals("09/12/2026", m.date)
        assertEquals("21:00", m.time)
        assertEquals("Fútbol", m.sport)
        assertEquals("UEFA Champions League", m.competition)
        assertEquals("Real Madrid", m.home)
        assertEquals("Arsenal", m.away)
        assertEquals(listOf("M+ Liga de Campeones", "TNT Sports 1"), m.channels)
        assertEquals(listOf("4152", "7781"), m.channelIds)
    }

    @Test
    fun scheduleConvierteHoraDeMadridAZonaLocal() {
        val list = listOf(Match("09/12/2026", "21:00", "LaLiga", "Betis", "Sevilla", listOf("DAZN")))
        val canary = Schedule.convertFromMadrid(list, TimeZone.getTimeZone("Atlantic/Canary"))
        assertEquals("09/12/2026", canary.first().date)
        assertEquals("20:00", canary.first().time)

        val same = Schedule.convertFromMadrid(list, TimeZone.getTimeZone("Europe/Madrid"))
        assertEquals("21:00", same.first().time)
    }

    @Test
    fun extraeYCruceEscudosDeEquiposYCompeticion() {
        val ftv = Schedule.parse(loadRes("futbolenlatv.html"))
        val withLogos = ftv.filter { it.homeLogo.startsWith("https://") && it.awayLogo.startsWith("https://") }
        assertTrue("futbolenlatv.html debe incluir escudos de equipos", withLogos.isNotEmpty())

        val logos = Schedule.extractTeamLogos(ftv)
        val first = withLogos.first()
        val liveGuideLike = listOf(
            Match("09/12/2026", "21:00", "LaLiga", "${first.home} CF", "FC ${first.away}", listOf("DAZN"), sport = "Fútbol"),
            Match("09/12/2026", "22:00", "NBA", "Lakers", "Celtics", listOf("M+"), sport = "Baloncesto"),
        )
        val enriched = Schedule.enrichLogos(liveGuideLike, logos)
        assertEquals(first.homeLogo, enriched[0].homeLogo)
        assertEquals(first.awayLogo, enriched[0].awayLogo)
        assertEquals("", enriched[1].homeLogo)

        val stgHtml = """
            <section class="stg-schedule-group" data-day="2026-12-11">
              <div class="stg-match" data-league="Fórmula 1">
                <div class="stg-match-time"><time datetime="2026-12-11T15:00:00">15:00</time></div>
                <img class="stg-match-league-logo" src="https://img2.sport-tv-guide.live/images/leaguem-f1-10.png">
                <span class="stg-match-sport">Motor</span>
                <a class="stg-match-event-link" href="/es/f1">GP de España</a>
                <span class="stg-match-competition">Fórmula 1</span>
              </div>
            </section>
        """.trimIndent()
        val parsed = LiveGuide.parse(stgHtml, "11/12/2026")
        assertEquals("https://img2.sport-tv-guide.live/images/leaguem-f1-10.png", parsed.first().leagueLogo)
    }

    @Test
    fun teamLogosEspnYAliasBilingues() {
        val espnSample = """
            {"sports":[{"leagues":[{"teams":[
              {"team":{"displayName":"Celta Vigo","shortDisplayName":"Celta","name":"Celta Vigo","location":"Celta Vigo","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/85.png"}]}},
              {"team":{"displayName":"Atlético Madrid","shortDisplayName":"Atlético","name":"Atlético Madrid","location":"Atlético","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/1068.png"}]}},
              {"team":{"displayName":"Manchester City","shortDisplayName":"Man City","name":"Manchester City","location":"Manchester City","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/382.png"}]}},
              {"team":{"displayName":"Sacramento Kings","shortDisplayName":"Kings","name":"Kings","location":"Sacramento","logos":[{"href":"https://a.espncdn.com/i/teamlogos/nba/500/sac.png"}]}}
            ]}]}]}
        """.trimIndent()
        val espnMap = TeamLogos.parseEspnTeamsJson(espnSample)
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/85.png&h=64&w=64", TeamLogos.lookup("Celta", espnMap))
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/85.png&h=64&w=64", TeamLogos.lookup("RC Celta de Vigo", espnMap))
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/1068.png&h=64&w=64", TeamLogos.lookup("Atlético de Madrid (F)", espnMap))
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/382.png&h=64&w=64", TeamLogos.lookup("Man City", espnMap))
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/nba/500/sac.png&h=64&w=64", TeamLogos.lookup("Sacramento Kings", espnMap))

        val ftvFast = TeamLogos.parseFutbolEnLaTvFast(loadRes("futbolenlatv.html"))
        assertTrue("La extracción regex de futbolenlatv debe sacar decenas de escudos", ftvFast.size >= 10)
    }

    @Test
    fun teamLogosPorDeporteEuroligaAcbYCopaDelRey() {
        val espnFootball = TeamLogos.parseEspnTeamsJson(
            """
            {"sports":[{"leagues":[{"teams":[
              {"team":{"displayName":"Paris FC","shortDisplayName":"Paris FC","name":"Paris FC","location":"Paris","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/paris_fc.png"}]}},
              {"team":{"displayName":"FC Cartagena","shortDisplayName":"Cartagena","name":"FC Cartagena","location":"Cartagena","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/5419.png"}]}},
              {"team":{"displayName":"Real Zaragoza","shortDisplayName":"Real Zaragoza","name":"Real Zaragoza","location":"Real Zaragoza","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/91.png"}]}},
              {"team":{"displayName":"Real Oviedo","shortDisplayName":"Real Oviedo","name":"Real Oviedo","location":"Real Oviedo","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/92.png"}]}},
              {"team":{"displayName":"Real Madrid","shortDisplayName":"Real Madrid","name":"Real Madrid","location":"Real Madrid","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/86.png"}]}},
              {"team":{"displayName":"Sevilla","shortDisplayName":"Sevilla","name":"Sevilla","location":"Sevilla","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/243.png"}]}},
              {"team":{"displayName":"Villarreal","shortDisplayName":"Villarreal","name":"Villarreal","location":"Villarreal","logos":[{"href":"https://a.espncdn.com/i/teamlogos/soccer/500/102.png"}]}}
            ]}]}]}
            """.trimIndent(),
        )
        val ftvCopa = TeamLogos.parseFutbolEnLaTvFast(
            """
            <td class="local"><span title="Antequera">Antequera</span><img src="x.webp" alt-img="https://static.futbolenlatv.com/img/32/antequera.png"></td>
            """.trimIndent(),
        )
        val euroleague = TeamLogos.parseEuroleagueClubsJson(
            """
            {"data":[
              {"code":"OLY","name":"Olympiacos Piraeus","abbreviatedName":"Olympiacos","editorialName":"Olympiacos","images":{"crest":"https://cdn.euro/oly.png"}},
              {"code":"PRS","name":"Paris Basketball","abbreviatedName":"Paris","editorialName":"Paris","images":{"crest":"https://cdn.euro/paris_basket.png"}},
              {"code":"MIL","name":"Armani Olimpia Milan","abbreviatedName":"Milan","editorialName":"Milan","images":{"crest":"https://cdn.euro/milan.png"}}
            ]}
            """.trimIndent(),
        )
        val acb = TeamLogos.parseAcbClubsHtml(
            """
            <img alt="Asisa Joventut logo" src="https://static.acb.com/joventut.png">
            <img alt="Kosner Baskonia logo" src="https://static.acb.com/baskonia.png">
            <img alt="Unicaja logo" src="https://static.acb.com/unicaja.png">
            <img alt="Casademont Zaragoza logo" src="https://static.acb.com/zaragoza_acb.png">
            """.trimIndent(),
        )

        val general = LinkedHashMap<String, String>(espnFootball).apply { putAll(ftvCopa) }
        val basket = LinkedHashMap<String, String>(euroleague).apply { putAll(acb) }
        val catalog = TeamLogos.Catalog(general = general, basket = basket, complete = true)

        val enriched = TeamLogos.enrich(
            listOf(
                Match("14/12/2026", "20:45", "Euroleague", "Paris", "Olympiakos", listOf("M+"), sport = "Baloncesto"),
                Match("14/12/2026", "21:00", "Copa del Rey", "Cartagena", "Sevilla", listOf("DAZN"), sport = "Fútbol"),
                Match("14/12/2026", "21:00", "Copa del Rey", "Antequera", "Villarreal", listOf("DAZN"), sport = "Fútbol"),
                Match("14/12/2026", "18:00", "Liga Endesa", "Joventut", "Unicaja", listOf("M+"), sport = "Baloncesto"),
                Match("15/12/2026", "21:00", "Copa del Rey", "Zaragoza", "Oviedo", listOf("LA 1"), sport = "Fútbol"),
                Match("15/12/2026", "19:00", "Liga Endesa", "Zaragoza", "Baskonia", listOf("M+"), sport = "Baloncesto"),
            ),
            catalog,
        )

        // Baloncesto: Paris usa Paris Basketball (NO Paris FC!) y Olympiakos (con k) casa con Olympiacos
        assertEquals("https://cdn.euro/paris_basket.png", enriched[0].homeLogo)
        assertEquals("https://cdn.euro/oly.png", enriched[0].awayLogo)
        // Copa del Rey: Cartagena (ESPN Copa) + Antequera (futbolenlatv) + Real Zaragoza / Real Oviedo sin prefijo "Real"
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/5419.png&h=64&w=64", enriched[1].homeLogo)
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/243.png&h=64&w=64", enriched[1].awayLogo)
        assertEquals("https://static.futbolenlatv.com/img/32/antequera.png", enriched[2].homeLogo)
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/102.png&h=64&w=64", enriched[2].awayLogo)
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/91.png&h=64&w=64", enriched[4].homeLogo)
        assertEquals("https://a.espncdn.com/combiner/i?img=/i/teamlogos/soccer/500/92.png&h=64&w=64", enriched[4].awayLogo)
        // ACB Liga Endesa: Zaragoza en baloncesto usa Casademont Zaragoza (NO Real Zaragoza de fútbol!)
        assertEquals("https://static.acb.com/joventut.png", enriched[3].homeLogo)
        assertEquals("https://static.acb.com/unicaja.png", enriched[3].awayLogo)
        assertEquals("https://static.acb.com/zaragoza_acb.png", enriched[5].homeLogo)
        assertEquals("https://static.acb.com/baskonia.png", enriched[5].awayLogo)
        // Paris FC en fútbol NO debe secuestrar "Paris" genérico ni sustituir baloncesto si falta
        val noBasketCat = TeamLogos.Catalog(general = general, basket = emptyMap(), complete = false)
        assertEquals("", TeamLogos.lookupForSport("Paris", "Baloncesto", noBasketCat))
        assertFalse("Real Madrid no debe registrar 'madrid' pelado", espnFootball.containsKey("madrid"))
    }

    @Test
    fun parseaYCombinaTodosLosCanalesDeLaFichaDelEvento() {
        val eventHtml = """
            <div class="stg-match-stations">
              <span class="stg-station" title="DAZN España [España]">
                <picture><source srcset="https://img2.sport-tv-guide.live/images/tvm-station-dazn-espana-1686.png"></picture>
              </span>
              <span class="stg-station" title="DAZN Italia [Italia]">
                <picture><source srcset="https://img2.sport-tv-guide.live/images/tvm-station-dazn-it-1458.png"></picture>
              </span>
              <span class="stg-station" title="..."></span>
            </div>
            <div id="pickEventStation" data-id="278412211930">DAZN Laliga [ES]</div>
            <div id="pickEventStation" data-id="16863601311983">DAZN España [ES]</div>
            <div id="pickEventStation" data-id="1458685484366">DAZN Italia [IT]</div>
            <div id="pickEventStation" data-id="28612212100">Ziggo Sport [NL]</div>
            <div id="pickEventStation" data-id="5551221205530">CANAL+ Sport [PL]</div>
            <div id="pickEventStation" data-id="6571221200035">S Sport [TU]</div>
            <div id="pickEventStation" data-id="159501010309">ESPN+ [US]</div>
        """.trimIndent()

        val parsed = LiveGuide.parseEventStations(eventHtml)
        assertEquals(7, parsed.size)
        val itStation = parsed.first { it.name == "DAZN Italia" }
        assertEquals("1458", itStation.id)
        assertEquals("17", itStation.countryId)
        assertEquals("IT", itStation.countryTag)
        assertEquals("10", parsed.first { it.name == "Ziggo Sport" }.countryId)
        assertEquals("30", parsed.first { it.name == "CANAL+ Sport" }.countryId)
        assertEquals("35", parsed.first { it.name == "S Sport" }.countryId)
        assertEquals("1", parsed.first { it.name == "ESPN+" }.countryId)

        val base = Match(
            date = "21/12/2026",
            time = "21:00",
            competition = "La Liga EA Sports",
            home = "Athletic Bilbao",
            away = "Real Betis",
            channels = listOf("DAZN España", "DAZN Laliga"),
            channelIds = listOf("1686", "2784"),
            eventUrl = "/es/event/en-vivo-futbol-la-liga-athletic-bilbao-real-betis/1655719",
        )
        val merged = LiveGuide.mergeEventStations(
            base,
            parsed,
            idIndex = mapOf((Names.normalize("Ziggo Sport") to "10") to "286"),
        )
        // No duplica DAZN España ni DAZN Laliga, y añade Italia, Holanda (con su id #286), Polonia, Turquía y EE.UU.
        assertEquals(7, merged.channels.size)
        assertEquals("DAZN España", merged.channels[0])
        assertEquals("1686", merged.channelIds[0])
        val ziggoIdx = merged.channels.indexOf("Ziggo Sport [NL]")
        assertTrue(ziggoIdx >= 2)
        assertEquals("286", merged.channelIds[ziggoIdx])
        assertTrue(merged.channels.contains("DAZN Italia [IT]"))
        assertTrue(merged.channels.contains("CANAL+ Sport [PL]"))
        assertTrue(merged.channels.contains("ESPN+ [US]"))
    }
}
