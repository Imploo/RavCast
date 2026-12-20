package nl.tv.ravcast

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Settings, the RavTube way: a panel that slides in from the right. ▲▼ move, OK chooses, ◀ or Back goes back.
 * Main page: the name senders see, "open automatically on a new cast" (display over other apps),
 * "wake the TV" (from standby, on a new cast), updates.
 */
class SettingsPanel(ctx: Context, private val host: Host) : FrameLayout(ctx) {
    interface Host {
        fun openOverlaySettings()
        fun updateNow()
        fun updateText(): Pair<String, Boolean> // value line, update waiting
        fun onPanelClosed()
    }

    private class Row(val label: String, val value: String?, val dot: Boolean = false, val more: Boolean = false, val action: () -> Unit)

    private val panel = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(44), dp(14), dp(20))
    }
    private val title = Rav.font(TextView(ctx)).apply {
        textSize = 17f
        setTextColor(Color.WHITE)
        setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), 0xB3000000.toInt())
    }
    private val hint = Rav.font(TextView(ctx)).apply {
        textSize = 9f
        setTextColor(0xE6FFFFFF.toInt())
    }
    private val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private var page = MAIN

    val isOpen get() = visibility == View.VISIBLE

    init {
        visibility = View.GONE
        isClickable = true
        // a soft darkening on the right, so the panel stays readable over the bokeh
        addView(View(ctx).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0x00000000, 0x33000000, 0x8C000000.toInt()))
        }, LayoutParams(-1, -1))
        addView(panel, LayoutParams(dp(WIDTH), -1, Gravity.END).apply { rightMargin = dp(24) })
        panel.addView(title, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(4); bottomMargin = dp(6) })
        panel.addView(hint, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(4); bottomMargin = dp(16) })
        panel.addView(list, LinearLayout.LayoutParams(-1, -2))
    }

    fun open() {
        page = MAIN
        build(focus = 0)
        if (isOpen) return
        visibility = View.VISIBLE
        alpha = 0f
        panel.translationX = dp(WIDTH + 24).toFloat()
        animate().alpha(1f).setDuration(220).start()
        panel.animate().translationX(0f).setDuration(380).setInterpolator(DecelerateInterpolator(1.6f)).start()
    }

    fun close() {
        if (!isOpen) return
        hideKeyboard()
        panel.animate().translationX(dp(WIDTH + 24).toFloat()).setDuration(260).setInterpolator(DecelerateInterpolator(1.2f)).start()
        animate().alpha(0f).setDuration(260).withEndAction {
            visibility = View.GONE
            list.removeAllViews()
            host.onPanelClosed()
        }.start()
    }

    /** Values may have changed (back from Android's settings, update found): redraw, keep the focus. */
    fun refresh() {
        if (!isOpen || page != MAIN) return
        val focused = (0 until list.childCount).firstOrNull { list.getChildAt(it).hasFocus() } ?: 0
        build(focused)
    }

    /** Back / ◀: one page back, or close. */
    fun back() {
        if (page == NAME) { hideKeyboard(); page = MAIN; build(focus = 0) } else close()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val inText = findFocus() is EditText
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> { back(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (!inText) { back(); return true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    // stay inside the list
                    val i = (0 until list.childCount).firstOrNull { list.getChildAt(it).hasFocus() } ?: 0
                    val next = i + if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                    if (next in 0 until list.childCount) list.getChildAt(next).requestFocus()
                    return true
                }
            }
        } else if (event.keyCode == KeyEvent.KEYCODE_BACK) return true
        return super.dispatchKeyEvent(event)
    }

    private fun build(focus: Int) {
        list.removeAllViews()
        when (page) {
            MAIN -> {
                title.text = "Instellingen"
                hint.text = "▲▼ kiezen  ·  OK  ·  ◀ terug"
                val name = CastService.name(context)
                val auto = android.provider.Settings.canDrawOverlays(context)
                val (updateValue, waiting) = host.updateText()
                listOf(
                    Row("Naam in AirPlay", name, more = true) { page = NAME; build(focus = 0) },
                    Row("Automatisch openen",
                        if (auto) "Aan  ·  RavCast komt naar voren bij een nieuwe cast" else "Uit  ·  OK om aan te zetten",
                        dot = auto) { host.openOverlaySettings() },
                    Row("TV aanzetten",
                        if (CastService.wakeEnabled(context)) "Aan  ·  een cast haalt de TV uit stand-by" else "Uit  ·  OK om aan te zetten",
                        dot = CastService.wakeEnabled(context)) {
                        CastService.setWakeEnabled(context, !CastService.wakeEnabled(context))
                        build(focus = 2)
                    },
                    Row("Updates", updateValue, dot = waiting) { host.updateNow() },
                ).forEach { addRow(it) }
            }
            NAME -> {
                title.text = "Naam in AirPlay"
                hint.text = "Zo heet deze TV op je iPhone, iPad en Mac"
                val field = nameField()
                list.addView(field, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                addRow(Row("Opslaan", null) { save(field.text.toString()) })
                addRow(Row("Standaard", CastService.DEFAULT_NAME) { save(CastService.DEFAULT_NAME) })
            }
        }
        list.getChildAt(focus.coerceIn(0, list.childCount - 1))?.requestFocus()
    }

    private fun save(name: String) {
        CastService.setName(context, name)
        hideKeyboard()
        page = MAIN
        build(focus = 0)
    }

    private fun addRow(row: Row) {
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(12), dp(11))
            isFocusable = true
            isClickable = true
            elevation = dp(2).toFloat()
            setOnClickListener { row.action() }
        }
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        view.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        val label = Rav.sansMedium(TextView(context)).apply {
            textSize = 12.5f
            text = row.label
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        texts.addView(label)
        val value = row.value?.let { v ->
            Rav.font(TextView(context)).apply {
                textSize = 9.5f
                text = v
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }.also { texts.addView(it, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) }) }
        }
        if (row.dot) view.addView(View(context).apply { background = Rav.oval(Rav.AMBER) },
            LinearLayout.LayoutParams(dp(9), dp(9)).apply { leftMargin = dp(10) })
        val chevron = if (row.more) TextView(context).apply { text = "›"; textSize = 18f }
            .also { view.addView(it, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) }) } else null
        fun paint(f: Boolean) {
            view.background = Rav.row(context, f)
            label.setTextColor(if (f) Rav.INK else Color.WHITE)
            value?.setTextColor(if (f) 0x99101020.toInt() else Rav.SOFT)
            chevron?.setTextColor(if (f) Rav.INK else Rav.SOFT)
        }
        paint(false)
        view.setOnFocusChangeListener { _, f -> paint(f) }
        list.addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }

    private fun nameField() = EditText(context).apply {
        Rav.font(this, 400)
        textSize = 14f
        setText(CastService.name(context))
        setSelection(text.length)
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        imeOptions = EditorInfo.IME_ACTION_DONE
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setTextColor(Rav.INK)
        setHintTextColor(0x66101020)
        background = Rav.row(context, true)
        setOnEditorActionListener { v, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { save(v.text.toString()); true } else false
        }
        setOnFocusChangeListener { v, f ->
            v.background = Rav.row(context, f)
            (v as EditText).setTextColor(if (f) Rav.INK else Color.WHITE)
        }
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun dp(v: Number) = Rav.dp(context, v)

    companion object {
        private const val WIDTH = 360
        private const val MAIN = 0
        private const val NAME = 1
    }
}
