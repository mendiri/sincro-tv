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

    @Test
    fun buffersReutilizadosConTamaniosVariables() {
        val p = proc(500)
        // Alimenta bloques de tamaños distintos (pequeño -> grande -> mediano) para validar scratch buffers reutilizados
        val b1 = feed(p, 1, 200)
        assertEquals(200, b1.size)
        assertEquals(0, b1.max().toInt())

        val b2 = feed(p, 201, 1000)
        assertEquals(1000, b2.size)
        // Las primeras 300 muestras aún son silencio (200+300=500 ms de retardo); desde índice 300 salen 1..700
        assertEquals(0, b2[299].toInt())
        assertEquals(1, b2[300].toInt())
        assertEquals(700, b2[999].toInt())

        val b3 = feed(p, 1201, 400)
        assertEquals(400, b3.size)
        assertEquals(701, b3[0].toInt())
        assertEquals(1100, b3[399].toInt())
    }
}
