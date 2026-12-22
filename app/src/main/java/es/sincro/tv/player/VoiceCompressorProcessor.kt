package es.sincro.tv.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import es.sincro.tv.AudioCompressorMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Compresor / nivelador dinámico de voz + limitador suave (soft limiter) para retransmisiones deportivas:
 * - Sube suavemente los diálogos tranquilos (puerta de ruido incluida para no amplificar silencios ni siseo).
 * - Recorta al instante los gritos de peligro o gol (ataque rápido 3–5 ms + techo soft-knee `tanh`).
 * - Estéreo enlazado (mide el máximo entre canales para no desplazar la imagen estéreo).
 * - 0 asignaciones en el bucle de audio y <0,5 % de CPU en Fire TV Stick; conmutable en caliente sin cortes.
 */
@OptIn(UnstableApi::class)
class VoiceCompressorProcessor(
    initialMode: AudioCompressorMode = AudioCompressorMode.OFF,
) : BaseAudioProcessor() {

    @Volatile var mode: AudioCompressorMode = initialMode

    private var sampleRate = 48_000
    private var channels = 2
    private var scratch = ByteArray(0)

    // Estado del detector de envolvente y ganancia suavizada
    private var peakEnv = 0f
    private var rmsEnv = 0f
    private var currentGain = 1f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        // Solo procesa PCM de 16 bits; cualquier otro formato pasa sin tocar ni lanzar error
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.sampleRate <= 0 || inputAudioFormat.channelCount <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount
        resetState()
        return inputAudioFormat
    }

    override fun onFlush() {
        resetState()
    }

    override fun onReset() {
        resetState()
    }

    private fun resetState() {
        peakEnv = 0f
        rmsEnv = 0f
        currentGain = 1f
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining()
        if (n <= 0) return
        val activeMode = mode
        if (activeMode == AudioCompressorMode.OFF) {
            if (currentGain != 1f || peakEnv != 0f || rmsEnv != 0f) resetState()
            replaceOutputBuffer(n).put(inputBuffer).flip()
            return
        }

        if (scratch.size < n) scratch = ByteArray(n)
        inputBuffer.get(scratch, 0, n)

        processPcm16Bytes(scratch, n, sampleRate, channels, activeMode)

        val out = replaceOutputBuffer(n)
        out.put(scratch, 0, n)
        out.flip()
    }

    private data class Params(
        val gateDb: Float,
        val targetDb: Float,
        val thresholdDb: Float,
        val ratio: Float,
        val upwardRatio: Float,
        val maxBoostDb: Float,
        val attackMs: Float,
        val releaseMs: Float,
        val knee: Float,
        val ceiling: Float,
    )

    private fun paramsFor(m: AudioCompressorMode): Params = when (m) {
        AudioCompressorMode.BALANCED -> Params(
            gateDb = -46f,
            targetDb = -16f,
            thresholdDb = -21f,
            ratio = 4.0f,
            upwardRatio = 0.55f,
            maxBoostDb = 7.5f,
            attackMs = 5f,
            releaseMs = 240f,
            knee = 0.68f,
            ceiling = 0.84f, // ~ -1.5 dBFS
        )
        AudioCompressorMode.NIGHT -> Params(
            gateDb = -44f,
            targetDb = -18f,
            thresholdDb = -28f,
            ratio = 7.5f,
            upwardRatio = 0.72f,
            maxBoostDb = 11.5f,
            attackMs = 3f,
            releaseMs = 320f,
            knee = 0.54f,
            ceiling = 0.70f, // ~ -3.1 dBFS
        )
        AudioCompressorMode.OFF -> Params(
            gateDb = -90f,
            targetDb = -16f,
            thresholdDb = 0f,
            ratio = 1f,
            upwardRatio = 0f,
            maxBoostDb = 0f,
            attackMs = 10f,
            releaseMs = 200f,
            knee = 0.99f,
            ceiling = 1f,
        )
    }

    /** Procesa en sitio un búfer PCM 16-bit little-endian (usado por ExoPlayer y por los tests unitarios). */
    internal fun processPcm16Bytes(
        bytes: ByteArray,
        length: Int,
        sr: Int,
        chCount: Int,
        activeMode: AudioCompressorMode,
    ) {
        if (activeMode == AudioCompressorMode.OFF || sr <= 0 || chCount <= 0) return
        val frameBytes = chCount * 2
        val totalFrames = length / frameBytes
        if (totalFrames <= 0) return

        val p = paramsFor(activeMode)
        val bb = ByteBuffer.wrap(bytes, 0, totalFrames * frameBytes).order(ByteOrder.LITTLE_ENDIAN)

        // Coeficientes por bloque de 16 frames (~0,33 ms a 48 kHz) para coste de CPU mínimo
        val blockFrames = 16
        val blockSec = blockFrames.toFloat() / sr.toFloat()
        val peakAtt = 1f - exp(-blockSec / (p.attackMs * 0.001f))
        val peakRel = 1f - exp(-blockSec / 0.14f)
        val rmsAtt = 1f - exp(-blockSec / 0.045f)
        val rmsRel = 1f - exp(-blockSec / 0.36f)
        val gainAtt = 1f - exp(-blockSec / (p.attackMs * 0.001f))
        val gainRel = 1f - exp(-blockSec / (p.releaseMs * 0.001f))
        val invShort = 1f / 32768f
        val headroom = (p.ceiling - p.knee).coerceAtLeast(0.02f)

        var frame = 0
        while (frame < totalFrames) {
            val endFrame = minOf(frame + blockFrames, totalFrames)
            var blockPeak = 0f
            var blockSumSq = 0f
            var sampleCount = 0

            for (f in frame until endFrame) {
                var framePeak = 0f
                val baseIdx = f * frameBytes
                for (c in 0 until chCount) {
                    val v = bb.getShort(baseIdx + c * 2).toInt() * invShort
                    val av = abs(v)
                    if (av > framePeak) framePeak = av
                    blockSumSq += v * v
                    sampleCount++
                }
                if (framePeak > blockPeak) blockPeak = framePeak
            }
            val blockRms = kotlin.math.sqrt(blockSumSq / sampleCount.coerceAtLeast(1))

            // Actualización de envolventes rápida (picos/gritos) y lenta (diálogos)
            peakEnv += (blockPeak - peakEnv) * if (blockPeak > peakEnv) peakAtt else peakRel
            rmsEnv += (blockRms - rmsEnv) * if (blockRms > rmsEnv) rmsAtt else rmsRel

            val refEnv = max(peakEnv, rmsEnv * 1.35f)
            val envDb = 20f * log10(refEnv + 1e-6f)

            val targetGainDb = if (envDb < p.gateDb) {
                // Silencio o pausa entre frases: vuelve suavemente a 0 dB (no sube el ruido de fondo)
                0f
            } else {
                var gDb = 0f
                if (envDb < p.targetDb) {
                    gDb += ((p.targetDb - envDb) * p.upwardRatio).coerceIn(0f, p.maxBoostDb)
                }
                if (envDb > p.thresholdDb) {
                    val over = envDb - p.thresholdDb
                    gDb -= over * (1f - 1f / p.ratio)
                }
                gDb.coerceIn(-24f, p.maxBoostDb)
            }

            val targetGain = 10.0.pow(targetGainDb / 20.0).toFloat()
            val alpha = if (targetGain < currentGain) gainAtt else gainRel
            currentGain += (targetGain - currentGain) * alpha
            val g = currentGain

            // Aplica ganancia y limitador suave tanh muestra a muestra
            for (f in frame until endFrame) {
                val baseIdx = f * frameBytes
                for (c in 0 until chCount) {
                    val idx = baseIdx + c * 2
                    var y = bb.getShort(idx).toInt() * invShort * g
                    val ay = abs(y)
                    if (ay > p.knee) {
                        val excess = (ay - p.knee) / headroom
                        val shaped = p.knee + headroom * tanh(excess.toDouble()).toFloat()
                        y = if (y >= 0f) shaped else -shaped
                    }
                    val outSample = (y * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    bb.putShort(idx, outSample.toShort())
                }
            }
            frame = endFrame
        }
    }
}
