package nl.tv.ravcast

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * The screen. Owns nothing that plays: it shows what [Cast] is playing. Leaving (Back, Home, another app)
 * only detaches the picture; the cast keeps running in [CastService], and opening RavCast again shows it.
 */
class MainActivity : Activity(), Cast.Listener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var mirrorView: SurfaceView
    private lateinit var videoView: SurfaceView
    private lateinit var idle: LinearLayout
    private lateinit var hint: TextView
    private lateinit var blip: TextView
    private var mirrorW = 0
    private var mirrorH = 0
    private var videoW = 0
    private var videoH = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Cast.init(this)
        CastService.start(this)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        mirrorView = SurfaceView(this)
        videoView = SurfaceView(this)
        root.addView(mirrorView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addView(videoView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        mirrorView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = Cast.attachMirror(h.surface)
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = Cast.mirrorResized()
            override fun surfaceDestroyed(h: SurfaceHolder) = Cast.attachMirror(null)
        })
        videoView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = Cast.attachVideo(h.surface)
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) = Cast.attachVideo(null)
        })

        idle = buildIdle()
        root.addView(idle, FrameLayout.LayoutParams(-1, -1))
        blip = text("", 15f, 400).apply {
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { setColor(0xCC101020.toInt()); cornerRadius = dp(10).toFloat() }
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
        }
        root.addView(blip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(24), dp(24), 0) })
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        Cast.listener = this
        Cast.setVisible(true)
    }

    override fun onResume() {
        super.onResume()
        val u = Updater.shared(this)
        showUpdate(u.available != null)
        overlayButton.visibility = if (Settings.canDrawOverlays(this)) View.GONE else View.VISIBLE
        if (overlayButton.visibility == View.VISIBLE) overlayButton.requestFocus()
        u.check { showUpdate(it != null) }
    }

    override fun onStop() {
        Cast.setVisible(false)
        if (Cast.listener === this) Cast.listener = null
        super.onStop()
    }

    // ---- Cast.Listener ----

    override fun onMode(mode: Cast.Mode) {
        mirrorView.visibility = if (mode == Cast.Mode.MIRROR) View.VISIBLE else View.INVISIBLE
        videoView.visibility = if (mode == Cast.Mode.VIDEO) View.VISIBLE else View.INVISIBLE
        idle.visibility = if (mode == Cast.Mode.MIRROR || mode == Cast.Mode.VIDEO) View.GONE else View.VISIBLE
        hint.text = when (mode) {
            Cast.Mode.AUDIO -> "Muziek via AirPlay"
            else -> "Kies “${CastService.NAME}” bij AirPlay of Scherm synchroniseren"
        }
    }

    override fun onMirrorSize(width: Int, height: Int) {
        mirrorW = width; mirrorH = height
        fit(mirrorView, width, height)
    }

    override fun onMirrorFirstFrame() = nudge(mirrorView)

    override fun onVideoSize(width: Int, height: Int) {
        videoW = width; videoH = height
        fit(videoView, width, height)
        nudge(videoView)
    }

    /** Letterbox: the largest size with the picture's aspect ratio that fits the screen. */
    private fun fit(v: View, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        root.post {
            val sw = root.width.takeIf { it > 0 } ?: return@post
            val sh = root.height
            val scale = minOf(sw.toFloat() / w, sh.toFloat() / h)
            v.layoutParams = FrameLayout.LayoutParams((w * scale).toInt(), (h * scale).toInt(), Gravity.CENTER)
        }
    }

    /**
     * This TV sometimes shows a video layer unscaled (small, top left) until its geometry changes:
     * change it by a pixel and back once the first picture is up.
     */
    private fun nudge(v: View) {
        main.postDelayed({
            val lp = v.layoutParams as FrameLayout.LayoutParams
            if (lp.width <= 0) return@postDelayed
            v.layoutParams = FrameLayout.LayoutParams(lp.width - 2, lp.height, Gravity.CENTER)
            main.postDelayed({ v.layoutParams = FrameLayout.LayoutParams(lp.width, lp.height, Gravity.CENTER) }, 120)
        }, 300)
    }

    // ---- remote ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_PROG_YELLOW -> { if (down && event.repeatCount == 0) updateNow(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> if (Cast.mode == Cast.Mode.VIDEO) {
                if (down && event.repeatCount == 0) {
                    Cast.togglePause()
                    showBlip(if (Cast.videoPaused()) "❚❚" else "▶")
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> if (Cast.mode == Cast.Mode.VIDEO) {
                if (down) { Cast.seekBy(-10_000); showBlip("−10 s") }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (Cast.mode == Cast.Mode.VIDEO) {
                if (down) { Cast.seekBy(10_000); showBlip("+10 s") }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun updateNow() {
        val u = Updater.shared(this)
        if (u.busy) return showBlip("Update wordt gedownload…")
        u.available?.let { u.install(it); return }
        showBlip("Zoeken naar een update…")
        u.check(force = true) { r ->
            showUpdate(r != null)
            if (r != null) u.install(r) else showBlip("RavCast is up-to-date")
        }
    }

    private fun showUpdate(available: Boolean) {
        update.visibility = if (available) View.VISIBLE else View.GONE
    }

    private val hideBlip = Runnable { blip.visibility = View.GONE }

    private fun showBlip(msg: String) {
        blip.text = msg
        blip.visibility = View.VISIBLE
        main.removeCallbacks(hideBlip)
        main.postDelayed(hideBlip, 1500)
    }

    // ---- idle screen ----

    private lateinit var update: TextView
    private lateinit var overlayButton: TextView

    /**
     * "Weergeven vóór andere apps": lets [CastService] open RavCast when a new cast starts while another app is
     * on screen. Some TV builds have no screen for it; then the app's own settings page, else a hint.
     */
    private fun openOverlaySettings() {
        val pkg = Uri.parse("package:$packageName")
        for (action in listOf(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Settings.ACTION_APPLICATION_DETAILS_SETTINGS)) {
            try {
                startActivity(Intent(action, pkg))
                if (action != Settings.ACTION_MANAGE_OVERLAY_PERMISSION) showBlip("Zet “Weergeven vóór andere apps” aan")
                return
            } catch (_: ActivityNotFoundException) {
            }
        }
        showBlip("Deze TV heeft daar geen instelling voor")
    }

    private fun buildIdle(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF101020.toInt(), 0xFF1A1030.toInt(), 0xFF101020.toInt()))
        addView(ImageView(context).apply { setImageResource(R.drawable.ic_rav); alpha = 0.9f },
            LinearLayout.LayoutParams(dp(96), dp(100)).apply { bottomMargin = dp(20) })
        addView(text("RavCast", 44f, 300).apply { setTextColor(AMBER) })
        hint = text("", 18f, 300).apply { setTextColor(0xCCFFFFFF.toInt()) }
        addView(hint, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
        addView(text("Ga je tussendoor naar een andere app, dan loopt de cast door: open RavCast en hij is er weer.",
            13f, 300).apply { setTextColor(0x88FFFFFF.toInt()); gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(dp(560), -2).apply { topMargin = dp(28) })
        localIp()?.let { ip ->
            addView(text(ip, 12f, 300).apply { setTextColor(0x55FFFFFF) },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        }
        update = text("● Update klaar: gele knop", 13f, 400).apply { setTextColor(0xFFFFD54A.toInt()); visibility = View.GONE }
        addView(update, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(20) })
        overlayButton = text("Automatisch openen bij een nieuwe cast: aanzetten", 14f, 400).apply {
            setTextColor(Color.WHITE)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            isFocusable = true
            isClickable = true
            val normal = GradientDrawable().apply { setColor(0x22FFFFFF); cornerRadius = dp(20).toFloat() }
            val focused = GradientDrawable().apply {
                setColor(0x33FFB46B); cornerRadius = dp(20).toFloat(); setStroke(dp(2), AMBER)
            }
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(), normal)
            }
            setOnClickListener { openOverlaySettings() }
            visibility = View.GONE
        }
        addView(overlayButton, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(28) })
    }

    private var font: Typeface? = null

    private fun text(s: String, sp: Float, weight: Int) = TextView(this).apply {
        text = s
        textSize = sp
        if (font == null) font = try { resources.getFont(R.font.lexend_exa) } catch (e: Exception) { Typeface.DEFAULT }
        typeface = font
        fontVariationSettings = "'wght' $weight"
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (e: Exception) { null }

    companion object { private const val AMBER = 0xFFFFB46B.toInt() }
}
