package es.sincro.tv

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import es.sincro.tv.player.DelayAudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DelayTest {
    private fun proc(delayMs: Long) = DelayAudioProcessor(enableCrossfade = false).apply {
        configure(AudioProcessor.AudioFormat(1000, 1, C.ENCODING_PCM_16BIT))
        flush()
        this.delayMs = delayMs
    }

    private fun feed(p: DelayAudioProcessor, from: Int, n: Int): ShortArray {
        val inBuf = ByteBuffer.allocateDirect(n * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until n) inBuf.putShort((from + i).toShort())
        inBuf.flip()
        p.queueInput(inBuf)
        val out = p.output.order(ByteOrder.nativeOrder())
        return ShortArray(out.remaining() / 2) { out.short }
    }

    @Test
    fun retrasaLoJustoOffHeap() {
        val p = proc(1000)
        val first = feed(p, 1, 500)
        assertEquals(500, first.size)
        assertEquals(0, first.max().toInt())
        feed(p, 501, 500)
        val third = feed(p, 1001, 500)
        assertEquals(1, third[0].toInt())
        assertEquals(500, third[499].toInt())
    }

    @Test
    fun cambiarElRetardoAlVuelo() {
        val p = proc(1000)
        for (k in 0 until 6) feed(p, 1 + k * 500, 500)
        p.delayMs = 500
        val a = feed(p, 3001, 500)
        assertEquals(3001 - 500, a[0].toInt())
        p.delayMs = 2000
        val b = feed(p, 3501, 500)
        assertEquals(3501 - 2000, b[0].toInt())
    }

    @Test
    fun conservaHistorialAlReconectar() {
        val p = proc(1000)
        for (k in 0 until 6) feed(p, 1 + k * 500, 500) // 3 s acumulados
        assertTrue(p.historySeconds() >= 2.9f)
        p.preserveOnReset = true
        p.reset()
        p.configure(AudioProcessor.AudioFormat(1000, 1, C.ENCODING_PCM_16BIT))
        p.flush()
        assertTrue("El historial debería conservarse tras reconexión", p.historySeconds() >= 2.9f)
    }
}
