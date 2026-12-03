package es.sincro.tv

import android.app.Application
import android.os.Handler
import android.os.Looper
import es.sincro.tv.data.Playlist
import es.sincro.tv.data.SincroDb
import es.sincro.tv.net.VpnController
import es.sincro.tv.player.RadioPlayer
import es.sincro.tv.web.SetupServer

class App : Application() {
    lateinit var db: SincroDb
    lateinit var prefs: Prefs
    lateinit var vpn: VpnController
    val playlist by lazy { Playlist(filesDir, db, Updater.installedCode(this)) }
    val radio by lazy { RadioPlayer(this) }

    var server: SetupServer? = null

    /** Se llama (en el hilo principal) cuando se guardan ajustes desde el móvil o la tele. */
    var onConfigChanged: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    fun notifyConfigChanged() = main.post { onConfigChanged?.invoke() }

    /** Arranca la radio de fondo (en silencio) si el modo de audio usa radio. */
    fun startRadio() {
        if (prefs.audioMixMode != AudioMixMode.TV_ONLY && prefs.radioUrl.isNotBlank()) {
            radio.setDelay(prefs.delay)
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
