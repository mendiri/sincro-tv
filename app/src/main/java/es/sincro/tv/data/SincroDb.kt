package es.sincro.tv.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Base de datos SQLite + FTS4 de Sincro TV 2.0.
 * - Almacena la lista IPTV en disco en vez de mantener 50+ MB de objetos en RAM.
 * - Búsqueda instantánea por texto (FTS4) y navegación por categorías sin sobrecargar el Fire TV.
 * - Asignaciones de canales transaccionales (sin corrupción al apagar la tele).
 */
class SincroDb(ctx: Context) : SQLiteOpenHelper(ctx, "sincrotv2.db", null, VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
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
                toks TEXT NOT NULL,
                country TEXT
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_channels_grp ON channels(grp)")
        db.execSQL("CREATE VIRTUAL TABLE channels_fts USING fts4(norm, grp, tokenize=simple)")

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
        // Futuras migraciones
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

    /** Reemplaza toda la lista IPTV dentro de una única transacción rápida. */
    fun replaceChannels(list: List<Channel>, precomputed: ChannelIndex.Precomputed? = null) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("channels", null, null)
            db.delete("channels_fts", null, null)
            val insCh = db.compileStatement(
                "INSERT INTO channels(id, name, grp, url, norm, toks, country) VALUES(?,?,?,?,?,?,?)",
            )
            val insFts = db.compileStatement(
                "INSERT INTO channels_fts(docid, norm, grp) VALUES(?,?,?)",
            )
            for (i in list.indices) {
                val ch = list[i]
                val norm = precomputed?.norm?.get(i) ?: Names.normalize(ch.name)
                val toks = precomputed?.toks?.get(i)?.joinToString(" ") ?: Names.tokens(ch.name).joinToString(" ")
                val coSet = precomputed?.country?.get(i) ?: Countries.ofChannelSet(ch.name, ch.group)
                val coStr = coSet?.joinToString(",")
                val id = (i + 1).toLong()

                insCh.clearBindings()
                insCh.bindLong(1, id)
                insCh.bindString(2, ch.name)
                insCh.bindString(3, ch.group)
                insCh.bindString(4, ch.url)
                insCh.bindString(5, norm)
                insCh.bindString(6, toks)
                if (coStr == null) insCh.bindNull(7) else insCh.bindString(7, coStr)
                insCh.executeInsert()

                insFts.clearBindings()
                insFts.bindLong(1, id)
                insFts.bindString(2, norm)
                insFts.bindString(3, Names.normalize(ch.group))
                insFts.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Búsqueda instantánea FTS4 (por prefijo de palabra en nombre o categoría), con fallback LIKE. */
    fun searchChannels(query: String, limit: Int = 200): List<Channel> {
        val terms = Names.normalize(query).split(' ').filter { it.isNotBlank() }
        if (terms.isEmpty()) return sampleChannels(limit)
        val ftsQuery = terms.joinToString(" ") { "${it.replace("\"", "")}*" }
        val out = ArrayList<Channel>(minOf(limit, 64))
        try {
            val sql = """
                SELECT c.name, c.grp, c.url
                FROM channels_fts f
                JOIN channels c ON c.id = f.docid
                WHERE channels_fts MATCH ?
                LIMIT ?
            """.trimIndent()
            readableDatabase.rawQuery(sql, arrayOf(ftsQuery, limit.toString())).use { cur ->
                while (cur.moveToNext()) {
                    out += Channel(cur.getString(0), cur.getString(1), cur.getString(2))
                }
            }
        } catch (_: Exception) {
            // Fallback por LIKE si algún carácter raro molesta a FTS
        }
        if (out.isEmpty()) {
            val where = terms.joinToString(" AND ") { "norm LIKE ?" }
            val args = terms.map { "%$it%" }.toTypedArray() + limit.toString()
            readableDatabase.rawQuery("SELECT name, grp, url FROM channels WHERE $where LIMIT ?", args).use { cur ->
                while (cur.moveToNext()) {
                    out += Channel(cur.getString(0), cur.getString(1), cur.getString(2))
                }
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

    /** Carga ligera desde SQLite para construir ChannelIndex cuando hace falta matching masivo. */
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
        db.beginTransaction()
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
        db.beginTransaction()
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
        private const val VERSION = 1
    }
}
