package es.sincro.tv.player

/**
 * Watchdog de imagen congelada para streams IPTV en ExoPlayer:
 * detecta cuando el reproductor se queda atascado en STATE_READY (o buffering eterno)
 * sin avanzar frames ni posición de reproducción, aunque no salte onPlayerError.
 */
class StreamWatchdog(
    private val frozenTimeoutMs: Long = 10_000L,
    private val bufferingTimeoutMs: Long = 16_000L,
) {
    private var lastPosMs: Long = -1L
    private var lastFrames: Long = -1L
    private var lastProgressWallMs: Long = 0L
    private var bufferingStartWallMs: Long = 0L

    fun reset() {
        lastPosMs = -1L
        lastFrames = -1L
        lastProgressWallMs = 0L
        bufferingStartWallMs = 0L
    }

    /**
     * Evalúa una muestra periódica del reproductor.
     * Devuelve un motivo legible si el stream lleva demasiado tiempo congelado, o null si está sano.
     */
    fun check(
        nowWallMs: Long,
        isReady: Boolean,
        isBuffering: Boolean,
        playWhenReady: Boolean,
        positionMs: Long,
        renderedFrames: Long = -1L,
    ): String? {
        if (!playWhenReady) {
            reset()
            return null
        }
        if (isBuffering) {
            if (bufferingStartWallMs == 0L) bufferingStartWallMs = nowWallMs
            if (nowWallMs - bufferingStartWallMs >= bufferingTimeoutMs) {
                reset()
                return "buffer atascado (${bufferingTimeoutMs / 1000} s)"
            }
            return null
        }
        bufferingStartWallMs = 0L

        if (!isReady) {
            lastProgressWallMs = 0L
            return null
        }

        val moved = lastPosMs < 0L || positionMs != lastPosMs || (renderedFrames >= 0L && renderedFrames != lastFrames)
        if (moved) {
            lastPosMs = positionMs
            lastFrames = renderedFrames
            lastProgressWallMs = nowWallMs
            return null
        }
        if (lastProgressWallMs == 0L) {
            lastProgressWallMs = nowWallMs
            return null
        }
        if (nowWallMs - lastProgressWallMs >= frozenTimeoutMs) {
            reset()
            return "imagen congelada (${frozenTimeoutMs / 1000} s)"
        }
        return null
    }
}
