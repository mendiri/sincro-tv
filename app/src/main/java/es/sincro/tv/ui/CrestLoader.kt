package es.sincro.tv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Cargador ultraligero de escudos de equipos y competiciones para Fire TV:
 * - Caché en RAM acotada a 3 MB (LruCache) + caché en disco acotada a ~250 ficheros.
 * - Pool fijo de 3 hilos de prioridad mínima para no robar CPU ni al mando ni al vídeo.
 * - Decodificación reducida a máx. 64×64 px (~10 KB por escudo en RAM).
 * - Se vacía al entrar al reproductor vía [trimMemory].
 */
object CrestLoader {
    private const val MAX_MEM_BYTES = 3 * 1024 * 1024 // 3 MB máx en RAM
    private const val MAX_DISK_FILES = 250
    private const val TARGET_PX = 64

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "sincro-crest").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val mem = object : LruCache<String, Bitmap>(MAX_MEM_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Volatile private var cacheDirRef: File? = null
    @Volatile private var diskWriteCount = 0

    private fun diskDir(ctx: Context): File {
        cacheDirRef?.let { return it }
        return File(ctx.cacheDir, "crests").apply { mkdirs() }.also { cacheDirRef = it }
    }

    private fun keyFile(dir: File, url: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.img")
    }

    /** Libera la caché en RAM al abrir el reproductor de vídeo para dejar toda la memoria libre. */
    fun trimMemory() {
        runCatching { mem.evictAll() }
    }

    /** Carga un escudo de forma asíncrona en [view], con 1 reintento automático si falló durante el arranque de VPN. */
    fun load(view: ImageView, url: String?) {
        val clean = url?.trim().orEmpty()
        view.tag = clean
        if (clean.isBlank()) {
            view.setImageDrawable(null)
            view.visibility = View.GONE
            return
        }
        mem.get(clean)?.let { cached ->
            view.setImageBitmap(cached)
            view.visibility = View.VISIBLE
            return
        }
        view.setImageDrawable(null)
        view.visibility = View.GONE
        val appCtx = view.context.applicationContext
        enqueueFetch(appCtx, view, clean, attempt = 0)
    }

    private fun enqueueFetch(appCtx: Context, view: ImageView, clean: String, attempt: Int) {
        pool.execute {
            val bmp = fetchBitmap(appCtx, clean)
            if (bmp != null) {
                mem.put(clean, bmp)
                main.post {
                    if (view.tag == clean) {
                        view.setImageBitmap(bmp)
                        view.visibility = View.VISIBLE
                    }
                }
            } else if (attempt == 0) {
                main.postDelayed({
                    if (view.tag == clean && mem.get(clean) == null) {
                        enqueueFetch(appCtx, view, clean, attempt = 1)
                    }
                }, 1800L)
            }
        }
    }

    private fun fetchBitmap(ctx: Context, url: String): Bitmap? {
        val dir = diskDir(ctx)
        val f = keyFile(dir, url)
        if (f.exists() && f.length() > 32) {
            decodeBounded(f.readBytes())?.let { return it }
        }
        val bytes = try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11; AFTKA) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")
                .build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                val b = r.body?.bytes() ?: return null
                if (b.size < 32 || b.size > 1536 * 1024) return null
                b
            }
        } catch (_: Exception) {
            return null
        }
        val bmp = decodeBounded(bytes) ?: return null
        runCatching {
            f.writeBytes(bytes)
            if (++diskWriteCount % 40 == 0) pruneDisk(dir)
        }
        return bmp
    }

    private fun decodeBounded(bytes: ByteArray): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            val maxSide = maxOf(opts.outWidth, opts.outHeight)
            while (maxSide / (sample * 2) >= TARGET_PX) sample *= 2
            val real = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, real)
        } catch (_: Throwable) {
            null
        }
    }

    private fun pruneDisk(dir: File) {
        val files = dir.listFiles() ?: return
        if (files.size <= MAX_DISK_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_DISK_FILES).forEach { it.delete() }
    }
}
