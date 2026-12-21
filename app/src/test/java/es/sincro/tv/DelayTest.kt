package es.sincro.tv

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import es.sincro.tv.player.DelayAudioProcessor
import es.sincro.tv.player.VoiceCompressorProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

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

    private fun sinePcm16(amp: Float, frames: Int, sr: Int = 48_000, freqHz: Double = 440.0): ByteArray {
        val bytes = ByteArray(frames * 4) // stereo 16-bit
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * i / sr) * amp * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            bb.putShort(s)
            bb.putShort(s)
        }
        return bytes
    }

    private fun rmsTail(bytes: ByteArray): Float {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val total = bytes.size / 2
        val start = total / 2
        var sumSq = 0.0
        for (i in start until total) {
            val v = bb.getShort(i * 2).toDouble() / 32768.0
            sumSq += v * v
        }
        return sqrt(sumSq / (total - start)).toFloat()
    }

    private fun peakTail(bytes: ByteArray): Float {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val total = bytes.size / 2
        var pk = 0f
        for (i in (total / 2) until total) {
            val av = abs(bb.getShort(i * 2).toInt()) / 32768f
            if (av > pk) pk = av
        }
        return pk
    }

    @Test
    fun compresorDeVozNivelaDialogosYLimitaGritos() {
        val frames = 24_000 // 0,5 s a 48 kHz

        // 1) Modo OFF no altera ni un bit
        val offProc = VoiceCompressorProcessor(AudioCompressorMode.OFF)
        val origQuiet = sinePcm16(0.05f, frames)
        val offCopy = origQuiet.copyOf()
        offProc.processPcm16Bytes(offCopy, offCopy.size, 48_000, 2, AudioCompressorMode.OFF)
        assertTrue(origQuiet.contentEquals(offCopy))

        // 2) Modo Suave (BALANCED): sube diálogos bajos (-26 dBFS) y recorta gritos a fondo (0 dBFS)
        val balQuiet = sinePcm16(0.05f, frames)
        val balLoud = sinePcm16(0.98f, frames)
        val balProc1 = VoiceCompressorProcessor(AudioCompressorMode.BALANCED)
        balProc1.processPcm16Bytes(balQuiet, balQuiet.size, 48_000, 2, AudioCompressorMode.BALANCED)
        val balProc2 = VoiceCompressorProcessor(AudioCompressorMode.BALANCED)
        balProc2.processPcm16Bytes(balLoud, balLoud.size, 48_000, 2, AudioCompressorMode.BALANCED)

        val rawRatio = rmsTail(sinePcm16(0.98f, frames)) / rmsTail(origQuiet) // ~19.6x
        val balRatio = rmsTail(balLoud) / rmsTail(balQuiet)
        assertTrue("Suave debe subir diálogos tranquilos", rmsTail(balQuiet) > rmsTail(origQuiet) * 1.4f)
        assertTrue("Suave debe limitar picos por debajo del techo (-1,5 dBFS)", peakTail(balLoud) <= 0.85f)
        assertTrue("Suave debe reducir claramente la diferencia grito/diálogo ($balRatio vs $rawRatio)", balRatio < rawRatio * 0.45f)

        // 3) Modo Fuerte (NIGHT): aún más estable y con techo más bajo (-3 dBFS)
        val nightQuiet = sinePcm16(0.05f, frames)
        val nightLoud = sinePcm16(0.98f, frames)
        VoiceCompressorProcessor(AudioCompressorMode.NIGHT).processPcm16Bytes(nightQuiet, nightQuiet.size, 48_000, 2, AudioCompressorMode.NIGHT)
        VoiceCompressorProcessor(AudioCompressorMode.NIGHT).processPcm16Bytes(nightLoud, nightLoud.size, 48_000, 2, AudioCompressorMode.NIGHT)
        val nightRatio = rmsTail(nightLoud) / rmsTail(nightQuiet)
        assertTrue("Fuerte debe mantener techo <= 0.72", peakTail(nightLoud) <= 0.72f)
        assertTrue("Fuerte debe igualar aún más que Suave ($nightRatio vs $balRatio)", nightRatio < balRatio)

        // 4) Puerta de ruido: ruido muy bajo (-56 dBFS) NO debe amplificarse
        val noise = sinePcm16(0.0015f, frames)
        val noiseRmsBefore = rmsTail(noise)
        VoiceCompressorProcessor(AudioCompressorMode.NIGHT).processPcm16Bytes(noise, noise.size, 48_000, 2, AudioCompressorMode.NIGHT)
        assertTrue("La puerta de ruido debe evitar subir el siseo de fondo", rmsTail(noise) <= noiseRmsBefore * 1.15f)
    }
}
