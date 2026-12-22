package es.sincro.tv

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import es.sincro.tv.data.Channel
import es.sincro.tv.data.Countries
import es.sincro.tv.data.Stations
import es.sincro.tv.ui.Ui
import es.sincro.tv.ui.Ui.background
import es.sincro.tv.ui.Ui.badge
import es.sincro.tv.ui.Ui.dp
import es.sincro.tv.ui.Ui.hbox
import es.sincro.tv.ui.Ui.lp
import es.sincro.tv.ui.Ui.margins
import es.sincro.tv.ui.Ui.text
import es.sincro.tv.ui.Ui.vbox
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Selector de canales IPTV v3.2 respaldado por SQLite WAL + DiffUtil:
 * búsquedas instantáneas y navegación por categorías sin perder el foco del mando.
 */
class ChannelPickerActivity : Activity() {
    private val app get() = App.instance
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, _ -> })

    private var site: String? = null
    private var siteName: String? = null
    private var title: String? = null
    private var openGroup: String? = null
    private var query = ""

    private lateinit var heading: TextView
    private lateinit var info: TextView
    private lateinit var list: RecyclerView
    private val adapter = RowAdapter()

    private var job: Job? = null
    private var ranked: List<Channel>? = null

    private sealed class Row {
        data class Group(val name: String, val count: Int) : Row()
        data class Chan(val ch: Channel) : Row()
        data class Action(val label: String, val run: () -> Unit) : Row()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        site = intent.getStringExtra("site")
        siteName = intent.getStringExtra("siteName") ?: site
        title = intent.getStringExtra("title")

        val root = vbox().apply { setPadding(dp(48), dp(24), dp(48), dp(12)) }
        heading = text(26f, bold = true)
        root.addView(heading)
        info = text(15f, Ui.MUTED).apply { setPadding(0, dp(6), 0, dp(10)) }
        root.addView(info)

        val search = EditText(this).apply {
            hint = "Buscar canal (ej. dazn laliga, movistar)"
            setTextColor(Ui.FG)
            setHintTextColor(Ui.MUTED)
            setSingleLine()
            setBackgroundResource(R.drawable.item_bg)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        root.addView(search, lp())

        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ChannelPickerActivity)
            adapter = this@ChannelPickerActivity.adapter
            setPadding(dp(4), dp(8), dp(4), dp(24))
            clipToPadding = false
        }
        root.addView(list, lp(h = 0, weight = 1f))
        window.setBackgroundDrawable(background())
        setContentView(root)

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                refresh()
            }
        })

        scope.launch {
            if (app.playlist.isEmpty()) {
                info.text = "Cargando tu lista de canales…"
                val r = withContext(Dispatchers.IO) { runCatching { app.playlist.ensureLoaded(app.prefs.m3u) } }
                r.exceptionOrNull()?.let {
                    info.text = "No he podido cargar tu lista: ${it.message}"
                    return@launch
                }
            }
            refresh(focusFirst = true)
        }
    }

    private fun refresh(focusFirst: Boolean = false) {
        job?.cancel()
        job = scope.launch {
            val q = query.trim()
            if (q.isNotBlank()) delay(180)
            val grpSnap = openGroup
            val siteSnap = site
            val siteNameSnap = siteName
            val rows = withContext(Dispatchers.IO) {
                when {
                    q.isNotBlank() -> app.playlist.search(q, 300).map { Row.Chan(it) }
                    grpSnap != null -> app.playlist.channelsInGroup(grpSnap).map { Row.Chan(it) }
                    siteSnap != null && siteNameSnap != null -> {
                        if (ranked == null) {
                            withContext(Dispatchers.Main) { info.text = "Buscando los canales más parecidos…" }
                            val country = Stations.countryIndex(filesDir)[siteSnap] ?: Countries.ofStationName(siteNameSnap)
                            val cleanQuery = siteNameSnap.replace(Regex("""\s*\[[^\]]+\]\s*$"""), "").trim()
                            ranked = app.playlist.index().rank(cleanQuery, countryId = country).map { it.first }
                        }
                        ranked.orEmpty().map { Row.Chan(it) } + Row.Action("Ver todas las categorías…") {
                            site = null
                            refresh(true)
                        }
                    }
                    else -> app.playlist.groups()
                        .map { Row.Group(it.first, it.second) }
                        .sortedWith(compareBy({ !isSpanishSports(it.name) }, { !isSpanish(it.name) }, { it.name }))
                }
            }

            when {
                q.isNotBlank() -> {
                    heading.text = "Buscar «$q»"
                    info.text = if (rows.isEmpty()) "Ningún canal coincide." else "${rows.size}${if (rows.size == 300) "+" else ""} canales encontrados"
                }
                openGroup != null -> {
                    heading.text = openGroup
                    info.text = "${rows.size} canales · Atrás para volver a categorías"
                }
                site != null -> {
                    heading.text = "¿Cuál de tus canales es «$siteName»?"
                    val n = (rows.size - 1).coerceAtLeast(0)
                    info.text = if (n == 0) "No encuentro ninguno parecido. Búscalo arriba o abre todas las categorías."
                    else "Sugerencias ordenadas por coincidencia y calidad. Tu elección se recordará."
                }
                else -> {
                    heading.text = "Categorías de tu lista"
                    info.text = "${rows.size} categorías · ${app.playlist.count()} canales"
                }
            }

            adapter.submit(rows)
            list.scrollToPosition(0)
            if (focusFirst) list.post { list.getChildAt(0)?.requestFocus() }
        }
    }

    private fun isSpanish(g: String) = Regex("(?i)^(es|esp|españa|spain)\\b|\\b(españa|spain)\\b").containsMatchIn(g)
    private fun isSpanishSports(g: String) = isSpanish(g) && Regex("(?i)deport|sport|futbol|fútbol|laliga|dazn|movistar|m\\+").containsMatchIn(g)

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && openGroup != null && query.isBlank()) {
            openGroup = null
            refresh(true)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun choose(ch: Channel) {
        val targetSite = site
        if (targetSite != null) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching { app.prefs.setMapping(targetSite, ch) }
                }
                app.scheduleSyncPush()
                if (!isFinishing && !isDestroyed) {
                    startActivity(PlayerActivity.intent(this@ChannelPickerActivity, ch, title ?: ch.name))
                    finish()
                }
            }
        } else {
            startActivity(PlayerActivity.intent(this, ch, title ?: ch.name))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.VH>() {
        private var items = listOf<Row>()
        fun submit(newList: List<Row>) {
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = items.size
                override fun getNewListSize() = newList.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean {
                    val a = items[o]; val b = newList[n]
                    return when {
                        a is Row.Group && b is Row.Group -> a.name == b.name
                        a is Row.Chan && b is Row.Chan -> a.ch.url == b.ch.url
                        a is Row.Action && b is Row.Action -> a.label == b.label
                        else -> false
                    }
                }
                override fun areContentsTheSame(o: Int, n: Int): Boolean {
                    val a = items[o]; val b = newList[n]
                    return when {
                        a is Row.Group && b is Row.Group -> a == b
                        a is Row.Chan && b is Row.Chan -> a == b
                        a is Row.Action && b is Row.Action -> a.label == b.label
                        else -> false
                    }
                }
            })
            items = newList
            diff.dispatchUpdatesTo(this)
        }

        inner class VH(val box: LinearLayout, val name: TextView, val badgeView: TextView, val sub: TextView) : RecyclerView.ViewHolder(box)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val c = parent.context
            val box = c.vbox().apply {
                setBackgroundResource(R.drawable.item_bg)
                isFocusable = true
                isClickable = true
                setPadding(c.dp(18), c.dp(10), c.dp(18), c.dp(10))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(0, c.dp(3), 0, c.dp(3)) }
            }
            val top = c.hbox()
            val name = c.text(19f, bold = true)
            val b = c.badge("", Ui.ACCENT)
            top.addView(name, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            top.addView(b.margins(l = c.dp(8)))
            val sub = c.text(13.5f, Ui.MUTED)
            box.addView(top)
            box.addView(sub)
            return VH(box, name, b, sub)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            when (val r = items[position]) {
                is Row.Group -> {
                    h.name.text = "▸ ${r.name}"
                    h.badgeView.visibility = android.view.View.GONE
                    h.sub.text = "${r.count} canales"
                    h.box.setOnClickListener { openGroup = r.name; refresh(true) }
                }
                is Row.Chan -> {
                    h.name.text = r.ch.name
                    val q = r.ch.qualityBadge()
                    if (q != null) {
                        h.badgeView.text = q
                        h.badgeView.visibility = android.view.View.VISIBLE
                    } else {
                        h.badgeView.visibility = android.view.View.GONE
                    }
                    h.sub.text = r.ch.group
                    h.box.setOnClickListener { choose(r.ch) }
                }
                is Row.Action -> {
                    h.name.text = r.label
                    h.badgeView.visibility = android.view.View.GONE
                    h.sub.text = ""
                    h.box.setOnClickListener { r.run() }
                }
            }
        }
    }
}
