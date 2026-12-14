package es.sincro.tv.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Base de datos SQLite de Sincro TV 2.0 (v2 optimizada para Fire TV eMMC):
 * - Sin FTS4 pesado en inserción: importa 80.000+ canales en pocos segundos.
 * - Búsqueda directa por subcadena (LIKE sobre nombre y categoría normalizados) en ~30 ms.
 * - Asignaciones transaccionales y seguras.
 */
class SincroDb(ctx: Context) : SQLiteOpenHelper(ctx, "sincrotv2.db", null, VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.execSQL("PRAGMA synchronous = NORMAL")
        db.execSQL("PRAGMA temp_store = MEMORY")
        // En Android SQLite, PRAGMA busy_timeout devuelve una fila: execSQL() lanza SQLiteException (SQLITE_OK)
        db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE channels (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                grp TEXT NOT NULL,
                url TEXT NOT NULL,
                norm TEXT NOT NULL,
                grp_norm TEXT NOT NULL,
                toks TEXT NOT NULL,
                country TEXT
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_channels_grp ON channels(grp)")

        db.execSQL(
            """
            CREATE TABLE mappings (
                site_key TEXT NOT NULL,
                pos INTEGER NOT NULL,
                name TEXT NOT NULL,
                grp TEXT NOT NULL,
                url TEXT NOT NULL,
                PRIMARY KEY (site_key, pos)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_mappings_site ON mappings(site_key)")

        db.execSQL(
            """
            CREATE TABLE meta (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Quitar FTS4 lento de v2.0.0 y recrear tabla channels limpia (conserva mappings intactos!)
            db.execSQL("DROP TABLE IF EXISTS channels_fts")
            db.execSQL("DROP TABLE IF EXISTS channels")
            db.execSQL(
                """
                CREATE TABLE channels (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    grp TEXT NOT NULL,
                    url TEXT NOT NULL,
                    norm TEXT NOT NULL,
                    grp_norm TEXT NOT NULL,
                    toks TEXT NOT NULL,
                    country TEXT
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX idx_channels_grp ON channels(grp)")
            db.delete("meta", "k = ?", arrayOf("app_version"))
        }
    }

    // ---------- Metadatos ----------

    fun getMeta(key: String): String? =
        readableDatabase.rawQuery("SELECT v FROM meta WHERE k = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    fun setMeta(key: String, value: String) {
        val cv = ContentValues().apply { put("k", key); put("v", value) }
        writableDatabase.insertWithOnConflict("meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---------- Canales IPTV ----------

    fun channelCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM channels", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    /**
     * Inserción masiva ultrarrápida con caché de categorías (evita recalcular países/normalizaciones repetidas).
     */
    fun replaceChannels(list: List<Channel>, onProgress: ((Int, Int) -> Unit)? = null) {
        val db = writableDatabase
        val total = list.size
        val groupNormCache = HashMap<String, String>(512)
        val groupCountryCache = HashMap<String, Set<String>?>(512)

        db.beginTransactionNonExclusive()
        try {
            db.execSQL("DROP INDEX IF EXISTS idx_channels_grp")
            db.delete("channels", null, null)
            val insCh = db.compileStatement(
                "INSERT INTO channels(id, name, grp, url, norm, grp_norm, toks, country) VALUES(?,?,?,?,?,?,?,?)",
            )
            for (i in 0 until total) {
                val ch = list[i]
                val norm = Names.normalize(ch.name)
                val grpNorm = groupNormCache.getOrPut(ch.group) { Names.normalize(ch.group) }
                val toks = Names.tokensFromNormalized(norm).joinToString(" ")
                val coSet = Countries.ofChannelSetFast(ch.name, ch.group, groupCountryCache)
                val coStr = coSet?.joinToString(",")

                insCh.clearBindings()
                insCh.bindLong(1, (i + 1).toLong())
                insCh.bindString(2, ch.name)
                insCh.bindString(3, ch.group)
                insCh.bindString(4, ch.url)
                insCh.bindString(5, norm)
                insCh.bindString(6, grpNorm)
                insCh.bindString(7, toks)
                if (coStr == null) insCh.bindNull(8) else insCh.bindString(8, coStr)
                insCh.executeInsert()

                if (onProgress != null && (i % 5000 == 0 || i == total - 1)) {
                    onProgress(i + 1, total)
                }
            }
            db.execSQL("CREATE INDEX idx_channels_grp ON channels(grp)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Búsqueda rápida por subcadena en nombre y categoría normalizados. */
    fun searchChannels(query: String, limit: Int = 200): List<Channel> {
        val terms = Names.normalize(query).split(' ').filter { it.isNotBlank() }
        if (terms.isEmpty()) return sampleChannels(limit)
        val where = terms.joinToString(" AND ") { "(norm LIKE ? OR grp_norm LIKE ?)" }
        val args = ArrayList<String>(terms.size * 2 + 1)
        for (t in terms) {
            args += "%$t%"
            args += "%$t%"
        }
        args += limit.toString()
        val out = ArrayList<Channel>(minOf(limit, 64))
        readableDatabase.rawQuery(
            "SELECT name, grp, url FROM channels WHERE $where LIMIT ?",
            args.toTypedArray(),
        ).use { cur ->
            while (cur.moveToNext()) {
                out += Channel(cur.getString(0), cur.getString(1), cur.getString(2))
            }
        }
        return out
    }

    fun sampleChannels(limit: Int = 200): List<Channel> {
        val out = ArrayList<Channel>()
        readableDatabase.rawQuery("SELECT name, grp, url FROM channels LIMIT ?", arrayOf(limit.toString())).use { cur ->
            while (cur.moveToNext()) out += Channel(cur.getString(0), cur.getString(1), cur.getString(2))
        }
        return out
    }

    fun listGroups(): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        readableDatabase.rawQuery("SELECT grp, COUNT(*) FROM channels GROUP BY grp", null).use { cur ->
            while (cur.moveToNext()) {
                val g = cur.getString(0).ifBlank { "Sin categoría" }
                out += g to cur.getInt(1)
            }
        }
        return out
    }

    fun channelsInGroup(group: String): List<Channel> {
        val g = if (group == "Sin categoría") "" else group
        val out = ArrayList<Channel>()
        readableDatabase.rawQuery("SELECT name, grp, url FROM channels WHERE grp = ?", arrayOf(g)).use { cur ->
            while (cur.moveToNext()) out += Channel(cur.getString(0), cur.getString(1), cur.getString(2))
        }
        return out
    }

    fun loadIndexData(): ChannelIndex {
        val n = channelCount()
        val list = ArrayList<Channel>(n)
        val toks = ArrayList<Set<String>>(n)
        val country = ArrayList<Set<String>?>(n)
        val norm = ArrayList<String>(n)
        readableDatabase.rawQuery("SELECT name, grp, url, norm, toks, country FROM channels", null).use { cur ->
            while (cur.moveToNext()) {
                list += Channel(cur.getString(0), cur.getString(1), cur.getString(2))
                norm += cur.getString(3)
                toks += cur.getString(4).split(' ').filter { it.isNotEmpty() }.toHashSet()
                country += if (cur.isNull(5)) null else cur.getString(5).split(',').filter { it.isNotEmpty() }.toHashSet()
            }
        }
        return ChannelIndex(
            list,
            ChannelIndex.Precomputed(toks.toTypedArray(), country.toTypedArray(), norm.toTypedArray()),
        )
    }

    // ---------- Asignaciones (mappings) ----------

    fun getMappings(siteKey: String): List<Channel> {
        val out = ArrayList<Channel>()
        readableDatabase.rawQuery(
            "SELECT name, grp, url FROM mappings WHERE site_key = ? ORDER BY pos ASC",
            arrayOf(siteKey),
        ).use { cur ->
            while (cur.moveToNext()) {
                val ch = Channel(cur.getString(0), cur.getString(1), cur.getString(2))
                if (ch.url.isNotBlank() && !Playlist.isHeader(ch.name)) out += ch
            }
        }
        return out
    }

    fun setMappings(siteKey: String, list: List<Channel>) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.delete("mappings", "site_key = ?", arrayOf(siteKey))
            val unique = list.filter { it.url.isNotBlank() && !Playlist.isHeader(it.name) }.distinctBy { it.url }
            val stmt = db.compileStatement("INSERT INTO mappings(site_key, pos, name, grp, url) VALUES(?,?,?,?,?)")
            unique.forEachIndexed { idx, ch ->
                stmt.clearBindings()
                stmt.bindString(1, siteKey)
                stmt.bindLong(2, idx.toLong())
                stmt.bindString(3, ch.name)
                stmt.bindString(4, ch.group)
                stmt.bindString(5, ch.url)
                stmt.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setMappingsBulkRaw(all: Map<String, List<Channel>>) {
        if (all.isEmpty()) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement("INSERT INTO mappings(site_key, pos, name, grp, url) VALUES(?,?,?,?,?)")
            for ((key, list) in all) {
                db.delete("mappings", "site_key = ?", arrayOf(key))
                val unique = list.filter { it.url.isNotBlank() && !Playlist.isHeader(it.name) }.distinctBy { it.url }
                unique.forEachIndexed { idx, ch ->
                    stmt.clearBindings()
                    stmt.bindString(1, key)
                    stmt.bindLong(2, idx.toLong())
                    stmt.bindString(3, ch.name)
                    stmt.bindString(4, ch.group)
                    stmt.bindString(5, ch.url)
                    stmt.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun removeMapping(siteKey: String) {
        writableDatabase.delete("mappings", "site_key = ?", arrayOf(siteKey))
    }

    fun clearMappings() {
        writableDatabase.delete("mappings", null, null)
    }

    fun mappingCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(DISTINCT site_key) FROM mappings", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    /** Devuelve todas las claves con asignación en una única consulta SQLite rápida. */
    fun mappedSiteKeys(): Set<String> {
        val out = HashSet<String>(1024)
        readableDatabase.rawQuery("SELECT DISTINCT site_key FROM mappings", null).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out
    }

    fun exportMappingsJson(): JSONObject {
        val root = JSONObject()
        readableDatabase.rawQuery("SELECT site_key, name, grp, url FROM mappings ORDER BY site_key, pos ASC", null).use { cur ->
            while (cur.moveToNext()) {
                val key = cur.getString(0)
                val arr = root.optJSONArray(key) ?: JSONArray().also { root.put(key, it) }
                arr.put(
                    JSONObject()
                        .put("name", cur.getString(1))
                        .put("group", cur.getString(2))
                        .put("url", cur.getString(3)),
                )
            }
        }
        return root
    }

    companion object {
        private const val VERSION = 2
    }
}
