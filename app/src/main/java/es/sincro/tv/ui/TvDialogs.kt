package es.sincro.tv.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import es.sincro.tv.R
import es.sincro.tv.ui.Ui.dp
import es.sincro.tv.ui.Ui.hbox
import es.sincro.tv.ui.Ui.lp
import es.sincro.tv.ui.Ui.margins
import es.sincro.tv.ui.Ui.text
import es.sincro.tv.ui.Ui.vbox

/**
 * Diálogos nativos diseñados para TV (10-foot UI) con la identidad visual de Sincro TV:
 * tarjetas translúcidas cálidas, tipografía Outfit, foco melocotón nítido y navegación cómoda con D-Pad.
 */
object TvDialogs {

    data class Option(
        val title: String,
        val subtitle: String? = null,
        val badge: String? = null,
        val badgeColor: Int = Ui.OK,
        val selected: Boolean = false,
        val onClick: () -> Unit,
    )

    private fun isActivitySafe(activity: Activity): Boolean =
        !activity.isFinishing && !activity.isDestroyed

    private fun safeShow(activity: Activity, dlg: Dialog): Boolean {
        if (!isActivitySafe(activity)) return false
        return runCatching { dlg.show(); true }.getOrDefault(false)
    }

    fun safeDismiss(dlg: Dialog?) {
        if (dlg == null) return
        runCatching { if (dlg.isShowing) dlg.dismiss() }
    }

    private fun createShell(activity: Activity, widthDp: Int = 560, cancelable: Boolean = true): Pair<Dialog, LinearLayout> {
        val dlg = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(cancelable)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        val card = activity.vbox().apply {
            background = GradientDrawable().apply {
                setColor(0xF7FAF4F0.toInt())
                cornerRadius = activity.dp(20).toFloat()
                setStroke(activity.dp(1), 0x88B9B2C7.toInt())
            }
            setPadding(activity.dp(24), activity.dp(20), activity.dp(24), activity.dp(18))
            layoutParams = ViewGroup.LayoutParams(activity.dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dlg.setContentView(card)
        dlg.window?.setLayout(activity.dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        return dlg to card
    }

    /** Diálogo de selección con lista desplazable optimizada para mando de Fire TV. */
    fun showList(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        options: List<Option>,
        negativeLabel: String = "Cerrar",
        onNegative: (() -> Unit)? = null,
        widthDp: Int = 580,
    ): Dialog? {
        if (!isActivitySafe(activity)) return null
        val (dlg, card) = createShell(activity, widthDp = widthDp)
        card.addView(activity.text(21f, Ui.FG, bold = true).apply { text = title })
        if (!subtitle.isNullOrBlank()) {
            card.addView(activity.text(13.5f, Ui.MUTED).apply { text = subtitle; setPadding(0, activity.dp(4), 0, 0) })
        }

        val listBox = activity.vbox().apply { setPadding(0, activity.dp(12), 0, activity.dp(6)) }
        var firstFocus: View? = null
        var selectedFocus: View? = null

        for (opt in options) {
            val row = activity.hbox().apply {
                setBackgroundResource(R.drawable.item_bg)
                isFocusable = true
                isClickable = true
                setPadding(activity.dp(16), activity.dp(10), activity.dp(16), activity.dp(10))
                setOnClickListener {
                    safeDismiss(dlg)
                    opt.onClick()
                }
            }
            val textCol = activity.vbox()
            textCol.addView(
                activity.text(16.5f, Ui.FG, bold = opt.selected).apply {
                    text = opt.title
                },
            )
            if (!opt.subtitle.isNullOrBlank()) {
                textCol.addView(
                    activity.text(12.5f, Ui.MUTED).apply {
                        text = opt.subtitle
                        setPadding(0, activity.dp(2), 0, 0)
                    },
                )
            }
            row.addView(textCol, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (!opt.badge.isNullOrBlank()) {
                row.addView(
                    Ui.run { activity.badge(opt.badge, opt.badgeColor) }.margins(l = activity.dp(8)),
                )
            }
            listBox.addView(row, lp().apply { setMargins(0, activity.dp(3), 0, activity.dp(3)) })
            if (firstFocus == null) firstFocus = row
            if (opt.selected && selectedFocus == null) selectedFocus = row
        }

        val maxH = (activity.resources.displayMetrics.heightPixels * 0.62f).toInt()
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            addView(listBox)
        }
        val scrollLp = if (options.size > 7) lp(h = maxH) else lp()
        card.addView(scroll, scrollLp)

        val footer = activity.hbox().apply {
            gravity = Gravity.END
            setPadding(0, activity.dp(10), 0, 0)
        }
        footer.addView(
            Ui.run {
                activity.button(negativeLabel, compact = true) {
                    safeDismiss(dlg)
                    onNegative?.invoke()
                }
            },
        )
        card.addView(footer, lp())

        if (!safeShow(activity, dlg)) return null
        (selectedFocus ?: firstFocus)?.let { target ->
            scroll.post { target.requestFocus() }
        }
        return dlg
    }

    /** Diálogo informativo o de confirmación con diseño coherente de Sincro TV. */
    fun showMessage(
        activity: Activity,
        title: String,
        message: String,
        positiveLabel: String = "Vale",
        onPositive: (() -> Unit)? = null,
        negativeLabel: String? = null,
        onNegative: (() -> Unit)? = null,
        neutralLabel: String? = null,
        onNeutral: (() -> Unit)? = null,
        customContent: View? = null,
        widthDp: Int = 540,
    ): Dialog? {
        if (!isActivitySafe(activity)) return null
        val (dlg, card) = createShell(activity, widthDp = widthDp)
        card.addView(activity.text(21f, Ui.FG, bold = true).apply { text = title })
        if (customContent != null) {
            card.addView(customContent, lp().apply { setMargins(0, activity.dp(12), 0, 0) })
        }
        if (message.isNotBlank()) {
            card.addView(
                activity.text(15.5f, Ui.FG).apply {
                    text = message
                    setLineSpacing(0f, 1.3f)
                    setPadding(0, activity.dp(12), 0, activity.dp(6))
                },
            )
        }
        val footer = activity.hbox().apply {
            gravity = Gravity.END
            setPadding(0, activity.dp(12), 0, 0)
        }
        if (!neutralLabel.isNullOrBlank()) {
            footer.addView(
                Ui.run {
                    activity.button(neutralLabel, compact = true) {
                        safeDismiss(dlg)
                        onNeutral?.invoke()
                    }
                }.margins(r = activity.dp(8)),
            )
        }
        if (!negativeLabel.isNullOrBlank()) {
            footer.addView(
                Ui.run {
                    activity.button(negativeLabel, compact = true) {
                        safeDismiss(dlg)
                        onNegative?.invoke()
                    }
                }.margins(r = activity.dp(8)),
            )
        }
        val okBtn = Ui.run {
            activity.button(positiveLabel, compact = true) {
                safeDismiss(dlg)
                onPositive?.invoke()
            }
        }
        footer.addView(okBtn)
        card.addView(footer, lp())
        if (!safeShow(activity, dlg)) return null
        okBtn.post { okBtn.requestFocus() }
        return dlg
    }

    /** Diálogo de progreso no bloqueante visualmente pulido para operaciones de red/descarga. */
    fun showProgress(activity: Activity, message: String): Pair<Dialog?, (String) -> Unit> {
        if (!isActivitySafe(activity)) return null to {}
        val (dlg, card) = createShell(activity, widthDp = 460, cancelable = false)
        val row = activity.hbox()
        val spinner = ProgressBar(activity).apply { isIndeterminate = true }
        val tv = activity.text(16f, Ui.FG).apply { text = message; setLineSpacing(0f, 1.25f) }
        row.addView(spinner, lp(activity.dp(34), activity.dp(34)).apply { setMargins(0, 0, activity.dp(16), 0) })
        row.addView(tv, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row, lp())
        if (!safeShow(activity, dlg)) return null to {}
        return dlg to { txt ->
            if (isActivitySafe(activity)) runCatching { tv.text = txt }
        }
    }
}
