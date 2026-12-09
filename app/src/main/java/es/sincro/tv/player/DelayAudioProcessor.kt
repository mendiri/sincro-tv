package es.sincro.tv.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Procesador de audio de radio sincronizada v2.0:
 * - Usa un buffer circular fuera del heap de Java ([ByteBuffer.allocateDirect]) para evitar pausas de GC en Fire TV.
 * - Preserva el historial acumulado si la emisora sufre un microcorte y reconecta ([preserveOnReset]).
 * - Aplica crossfade suave (~10 ms) al cambiar el retardo en caliente para eliminar chasquidos.
 */
@OptIn(UnstableApi::class)
class DelayAudioProcessor(
    private val enableCrossfade: Boolean = true,
) : BaseAudioProcessor() {
    @Volatile var delayMs: Long = 0
    @Volatile var preserveOnReset: Boolean = false

    private var ring: ByteBuffer? = null
    private var ringSize = 0
    private var writePos = 0L
    private var bytesPerSec = 0
    private var sampleRate = 0
    private var channels = 1
    private var frame = 4
    private var prevDelayBytes = -1L
    private var lastStopRealtimeMs = 0L

    // Buffers reutilizables en el hilo de audio (0 asignaciones por paquete en régimen estacionario)
    private var inScratch = ByteArray(0)
    private var outScratch = ByteArray(0)
    private var fadeScratch = ByteArray(0)

    private fun ensureScratch(cur: ByteArray, need: Int): ByteArray =
        if (cur.size >= need) cur else ByteArray(need)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        val newFrame = inputAudioFormat.bytesPerFrame
        val newBps = inputAudioFormat.sampleRate * newFrame
        val formatChanged = newFrame != frame || newBps != bytesPerSec
        frame = newFrame
        bytesPerSec = newBps
        sampleRate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount
        if (formatChanged) {
            ring = null
            ringSize = 0
            writePos = 0L
            prevDelayBytes = -1L
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        val targetSize = (MAX_SEC * bytesPerSec).let { it - it % frame }
        if (targetSize <= 0) return
        val keep = preserveOnReset && ring != null && ringSize == targetSize && writePos > 0
        if (!keep) {
            ring = ByteBuffer.allocateDirect(targetSize).order(ByteOrder.nativeOrder())
            ringSize = targetSize
            writePos = 0L
            prevDelayBytes = -1L
        } else if (lastStopRealtimeMs > 0L) {
            // Rellena el pequeño hueco de reconexión con silencio para mantener el sincronismo temporal
            val gapMs = (System.currentTimeMillis() - lastStopRealtimeMs).coerceIn(0L, 15_000L)
            lastStopRealtimeMs = 0L
            val gapBytes = ((gapMs * bytesPerSec) / 1000L).let { it - it % frame }.toInt()
            if (gapBytes > 0) writeZeros(gapBytes)
        }
    }

    /** Marca el instante de caída temporal para compensar el hueco al reconectar. */
    fun markDisconnect() {
        lastStopRealtimeMs = System.currentTimeMillis()
    }

    /** Limpia explícitamente todo el historial (p. ej. al cambiar a otra emisora distinta). */
    fun clearHistory() {
        preserveOnReset = false
        lastStopRealtimeMs = 0L
        ring = null
        ringSize = 0
        writePos = 0L
        prevDelayBytes = -1L
    }

    override fun onReset() {
        if (!preserveOnReset) {
            ring = null
            ringSize = 0
            writePos = 0L
            prevDelayBytes = -1L
        }
    }

    fun historySeconds(): Float =
        if (bytesPerSec == 0) 0f else (writePos.toFloat() / bytesPerSec).coerceAtMost(MAX_SEC.toFloat())

    private fun writeZeros(count: Int) {
        val buf = ring ?: return
        val size = ringSize
        if (size == 0) return
        val chunk = ByteArray(minOf(count, 4096))
        var left = count
        var w = (writePos % size).toInt()
        while (left > 0) {
            val k = minOf(left, size - w, chunk.size)
            buf.position(w)
            buf.put(chunk, 0, k)
            w = (w + k) % size
            left -= k
        }
        writePos += count
    }

    private fun readAt(buf: ByteBuffer, startPos: Long, dest: ByteArray, length: Int) {
        val size = ringSize
        var rp = startPos
        var off = 0
        var remaining = length
        if (rp < 0) {
            val z = minOf(remaining.toLong(), -rp).toInt()
            java.util.Arrays.fill(dest, 0, z, 0.toByte())
            rp += z
            off += z
            remaining -= z
        }
        var r = (rp % size).toInt()
        while (remaining > 0) {
            val k = minOf(remaining, size - r)
            buf.position(r)
            buf.get(dest, off, k)
            r = (r + k) % size
            off += k
            remaining -= k
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining()
        if (n == 0) return
        val buf = ring
        val size = ringSize
        if (buf == null || size == 0 || n > size) {
            replaceOutputBuffer(n).put(inputBuffer).flip()
            return
        }

        // Copiar entrada al ring buffer directo usando buffer reutilizable
        inScratch = ensureScratch(inScratch, n)
        inputBuffer.get(inScratch, 0, n)
        var w = (writePos % size).toInt()
        var inOff = 0
        var left = n
        while (left > 0) {
            val k = minOf(left, size - w)
            buf.position(w)
            buf.put(inScratch, inOff, k)
            w = (w + k) % size
            inOff += k
            left -= k
        }
        writePos += n

        var d = delayMs * bytesPerSec / 1000L
        d -= d % frame
        d = d.coerceIn(0L, (size - n).toLong())

        outScratch = ensureScratch(outScratch, n)
        readAt(buf, writePos - n - d, outScratch, n)

        // Crossfade lineal corto (~10 ms) cuando cambia el retardo para eliminar chasquidos en streams reales
        val oldD = prevDelayBytes
        if (enableCrossfade && sampleRate >= 8000 && oldD >= 0 && abs(d - oldD) >= frame) {
            val fadeFrames = minOf((sampleRate / 100).coerceAtLeast(16), n / frame)
            val fadeBytes = fadeFrames * frame
            fadeScratch = ensureScratch(fadeScratch, fadeBytes)
            readAt(buf, writePos - n - oldD, fadeScratch, fadeBytes)
            val newBb = ByteBuffer.wrap(outScratch, 0, fadeBytes).order(ByteOrder.nativeOrder())
            val oldBb = ByteBuffer.wrap(fadeScratch, 0, fadeBytes).order(ByteOrder.nativeOrder())
            for (f in 0 until fadeFrames) {
                val alpha = f.toFloat() / fadeFrames
                val inv = 1f - alpha
                for (ch in 0 until channels) {
                    val idx = (f * channels + ch) * 2
                    val sNew = newBb.getShort(idx).toInt()
                    val sOld = oldBb.getShort(idx).toInt()
                    val mixed = (sOld * inv + sNew * alpha).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    newBb.putShort(idx, mixed.toShort())
                }
            }
        }
        prevDelayBytes = d

        val out = replaceOutputBuffer(n)
        out.put(outScratch, 0, n)
        out.flip()
    }

    companion object {
        const val MAX_SEC = 150
    }
}
