package es.sincro.tv

import es.sincro.tv.data.AutoAssign
import es.sincro.tv.data.Channel
import es.sincro.tv.data.ChannelIndex
import es.sincro.tv.data.Countries
import es.sincro.tv.data.Station
import es.sincro.tv.data.Stations
import org.junit.Test
import java.io.File

/**
 * Simulación real sobre tu lista completa (canales_iptv.csv) frente al informe previo de Claude.
 * Solo se ejecuta cuando se define la variable de entorno CANALES_CSV (en CI se omite).
 */
class RealAssignBenchmarkTest {
    @Test
    fun benchmarkRealContraClaude() {
        val csvPath = System.getenv("CANALES_CSV") ?: return
        val claudePath = System.getenv("CLAUDE_TSV") ?: return
        val reportOut = System.getenv("REPORT")

        val channels = ArrayList<Channel>(60_000)
        var lineNo = 0
        File(csvPath).bufferedReader(Charsets.UTF_8).useLines { seq ->
            for (raw in seq) {
                lineNo++
                if (lineNo == 1) continue
                val p = raw.split(';', limit = 3)
                if (p.size < 3) continue
                val grp = p[1].trim()
                val name = p[2].trim()
                if (name.isBlank() || name.contains("##") || name.all { !it.isLetterOrDigit() }) continue
                channels += Channel(name, grp, "u://$lineNo")
            }
        }
        val t0 = System.currentTimeMillis()
        val idx = ChannelIndex(channels)
        val tIdx = System.currentTimeMillis() - t0

        data class Row(val country: String, val name: String, val code: String, val claudeCnt: Int, val claudeAsg: String)
        val rows = File(claudePath).readLines(Charsets.UTF_8).mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 4) null
            else Row(p[0].removePrefix("\uFEFF"), p[1], p[2], p[3].toIntOrNull() ?: 0, p.getOrElse(4) { "" })
        }

        var oldOk = 0
        var newOk = 0
        var oldEs = 0; var newEs = 0; var totEs = 0
        val gained = ArrayList<String>()
        val lost = ArrayList<String>()
        val improvedEs = ArrayList<String>()
        val csvLines = ArrayList<String>(rows.size + 1)
        csvLines += "País (Live Guide);Canal de Live Guide;Código;Antes (Claude);Ahora (Sincro TV 2.2);Canal #1 elegido;Todos los canales IPTV asignados"

        val byCountry = LinkedHashMap<String, IntArray>() // [total, oldOk, newOk]

        val t1 = System.currentTimeMillis()
        for (r in rows) {
            val st = Station(r.name, r.country, "", r.code.removePrefix("#"))
            val cid = Stations.countryOf(st)
            val m = AutoAssign.clearMatches(idx, r.name, cid)
            val stat = byCountry.getOrPut(r.country) { IntArray(3) }
            stat[0]++
            if (r.claudeCnt > 0) { oldOk++; stat[1]++ }
            if (m.isNotEmpty()) { newOk++; stat[2]++ }
            if (r.country == "España") {
                totEs++
                if (r.claudeCnt > 0) oldEs++
                if (m.isNotEmpty()) newEs++
                if (m.size != r.claudeCnt || (m.isNotEmpty() && !r.claudeAsg.startsWith(m.first().name))) {
                    improvedEs += "  ${r.name}: ${r.claudeCnt} -> ${m.size} | #1=${m.firstOrNull()?.let { "${it.name} {${it.group}}" } ?: "—"}"
                }
            }
            if (r.claudeCnt == 0 && m.isNotEmpty()) {
                gained += "  [${r.country}] ${r.name} (${r.code}) -> ${m.size}: ${m.take(2).joinToString(" | ") { "${it.name} {${it.group}}" }}"
            }
            if (r.claudeCnt > 0 && m.isEmpty()) {
                lost += "  [${r.country}] ${r.name} (${r.code}) (antes ${r.claudeCnt}: ${r.claudeAsg.take(90)})"
            }
            val first = m.firstOrNull()?.let { "${it.name} {${it.group}}" } ?: ""
            val allStr = m.joinToString(" | ") { "${it.name} {${it.group}}" }
            csvLines += listOf(r.country, r.name, r.code, r.claudeCnt.toString(), m.size.toString(), first, allStr)
                .joinToString(";") { it.replace(';', ',') }
        }
        val tRun = System.currentTimeMillis() - t1

        if (!reportOut.isNullOrBlank()) {
            File(reportOut).writeText("\uFEFF" + csvLines.joinToString("\n"), Charsets.UTF_8)
        }

        println("=== BENCHMARK REAL (${channels.size} canales IPTV, ${rows.size} canales Live Guide) ===")
        println("Tiempo índice: ${tIdx} ms | Tiempo asignación total: ${tRun} ms")
        println("TOTAL: Claude $oldOk/${rows.size} (${oldOk * 100 / rows.size}%) -> Sincro TV 2.2: $newOk/${rows.size} (${newOk * 100 / rows.size}%)  [+${newOk - oldOk}]")
        println("ESPAÑA: Claude $oldEs/$totEs -> Sincro TV 2.2: $newEs/$totEs  [+${newEs - oldEs}]")
        println("Ganados (0 -> >0): ${gained.size} | Perdidos (>0 -> 0): ${lost.size}")
        println("\n--- TOP PAÍSES ---")
        byCountry.entries.sortedByDescending { it.value[0] }.take(15).forEach { (c, s) ->
            println("  $c: Claude ${s[1]}/${s[0]} -> v2.2 ${s[2]}/${s[0]} (${if (s[2] >= s[1]) "+" else ""}${s[2] - s[1]})")
        }
        println("\n--- MEJORAS EN ESPAÑA (${improvedEs.size}) ---")
        improvedEs.forEach { println(it) }
        println("\n--- MUESTRA GANADOS (primeros 45 de ${gained.size}) ---")
        gained.take(45).forEach { println(it) }
        println("\n--- PERDIDOS (${lost.size}) ---")
        lost.take(30).forEach { println(it) }
    }
}
