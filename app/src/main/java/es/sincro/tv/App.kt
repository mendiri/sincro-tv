package es.sincro.tv

import android.app.Application
import android.os.Handler
import android.os.Looper
import es.sincro.tv.data.Playlist
import es.sincro.tv.data.SincroDb
import es.sincro.tv.net.SyncClient
import es.sincro.tv.net.VpnController
import es.sincro.tv.player.RadioPlayer
import es.sincro.tv.web.SetupServer
import java.util.concurrent.Executors

class App : Application() {
    lateinit var db: SincroDb
    lateinit var prefs: Prefs
    lateinit var vpn: VpnController
    val playlist by lazy { Playlist(filesDir, db, Updater.installedCode(this)) }
    val radio by lazy { RadioPlayer(this) }

    var server: SetupServer? = null

    /** Evita bucles de re-subida mientras se aplica una configuración descargada de la Raspberry. */
    @Volatile var applyingRemoteSync: Boolean = false

    /** Se llama (en el hilo principal) cuando se guardan ajustes desde el móvil o la tele. */
    var onConfigChanged: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private val syncExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sincro-sync-push").apply { isDaemon = true }
    }
    private val pendingSyncPush = Runnable {
        if (!applyingRemoteSync && prefs.syncUrl.isNotBlank()) {
            syncExec.execute { runCatching { SyncClient.pushIfChanged(this) } }
        }
    }

    /** Programa una subida diferida (900 ms) a la Raspberry si hubo cambios reales. */
    fun scheduleSyncPush() {
        if (applyingRemoteSync || prefs.syncUrl.isBlank()) return
        main.removeCallbacks(pendingSyncPush)
        main.postDelayed(pendingSyncPush, 900L)
    }

    fun notifyConfigChanged(pushSync: Boolean = true) {
        main.post { onConfigChanged?.invoke() }
        if (pushSync && !applyingRemoteSync) scheduleSyncPush()
    }

    /** Arranca la radio de fondo (en silencio) si el modo de audio usa radio. */
    fun startRadio() {
        if (prefs.audioMixMode != AudioMixMode.TV_ONLY && prefs.radioUrl.isNotBlank()) {
            radio.setDelay(prefs.delay)
            radio.setCompressor(prefs.audioCompressor)
            radio.start(prefs.radioUrl, Http.UA)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        db = SincroDb(this)
        prefs = Prefs(this, db)
        vpn = VpnController(this)
    }

    companion object {
        lateinit var instance: App
    }
}
