package nl.tv.ravcast

import android.app.Activity
import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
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
import java.util.Date

/**
 * The screen. Owns nothing that plays: it shows what [Cast] is playing. Leaving (Back, Home, another app)
 * only detaches the picture; the cast keeps running in [CastService], and opening RavCast again shows it.
 *
 * Without a picture (waiting, or music) it shows the home screen in RavLauncher's style: drifting bokeh, the
 * header with clock and round buttons (update, settings), and what to do. Settings slide in from the right.
 */
class MainActivity : Activity(), Cast.Listener, SettingsPanel.Host {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var mirrorView: SurfaceView
    private lateinit var videoView: SurfaceView
    private lateinit var home: FrameLayout
    private lateinit var bokeh: BokehView
    private lateinit var clock: TextView
    private lateinit var updateBtn: ImageView
    private lateinit var settingsBtn: ImageView
    private lateinit var headline: TextView
    private lateinit var subline: TextView
    private lateinit var status: TextView
    private lateinit var statusDot: View
    private lateinit var settings: SettingsPanel
    private lateinit var blip: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyWake()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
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

        home = buildHome()
        root.addView(home, FrameLayout.LayoutParams(-1, -1))
        settings = SettingsPanel(this, this)
        root.addView(settings, FrameLayout.LayoutParams(-1, -1))
        blip = Rav.font(TextView(this), 400).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Rav.ROW_FILL); cornerRadius = dp(20).toFloat(); setStroke(maxOf(1, dp(0.75f)), Rav.ROW_EDGE)
            }
            setPadding(dp(18), dp(9), dp(18), dp(9))
            visibility = View.GONE
        }
        root.addView(blip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(36), dp(48), 0) })
        setContentView(root)
        settingsBtn.requestFocus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        applyWake()
    }

    /** Opened by a cast while the TV is in standby: switch the screen on, when "TV aanzetten" is on. */
    @Suppress("DEPRECATION")
    private fun applyWake() {
        val on = CastService.wakeEnabled(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setTurnScreenOn(on)
            setShowWhenLocked(on)
        } else {
            val flags = WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            if (on) window.addFlags(flags) else window.clearFlags(flags)
        }
    }

    override fun onStart() {
        super.onStart()
        Cast.listener = this
        Cast.setVisible(true)
        bokeh.running = home.visibility == View.VISIBLE
        tick.run()
        main.postDelayed(stayAwake, AWAKE_EVERY_MS)
    }

    override fun onResume() {
        super.onResume()
        val u = Updater.shared(this)
        showUpdate(u.available != null)
        u.check { showUpdate(it != null) }
        refreshStatus()
    }

    override fun onStop() {
        Cast.setVisible(false)
        if (Cast.listener === this) Cast.listener = null
        bokeh.running = false
        main.removeCallbacks(tick)
        main.removeCallbacks(stayAwake)
        super.onStop()
    }

    // ---- Cast.Listener ----

    override fun onMode(mode: Cast.Mode) {
        mirrorView.visibility = if (mode == Cast.Mode.MIRROR) View.VISIBLE else View.INVISIBLE
        videoView.visibility = if (mode == Cast.Mode.VIDEO) View.VISIBLE else View.INVISIBLE
        val showHome = mode == Cast.Mode.IDLE || mode == Cast.Mode.AUDIO
        home.visibility = if (showHome) View.VISIBLE else View.GONE
        bokeh.running = showHome
        if (!showHome && settings.isOpen) settings.close()
        if (showHome && !settings.isOpen) settingsBtn.requestFocus()
        refreshStatus()
    }

    override fun onMirrorSize(width: Int, height: Int) = fit(mirrorView, width, height)

    override fun onMirrorFirstFrame() = nudge(mirrorView)

    override fun onVideoSize(width: Int, height: Int) {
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

    // ---- keeping the TV on ----

    /**
     * Keeps the TV on during a cast. FLAG_KEEP_SCREEN_ON stops the screensaver and the normal screen timeout,
     * but not the TV's switch-off after inactivity (Google TV's energy saver, the TV's switch-off timer):
     * that counts presses on the remote, and a cast has none for hours. So while something is casting and
     * RavCast is on screen, it sends itself a key that means nothing ([KeyEvent.KEYCODE_UNKNOWN], swallowed in
     * [dispatchKeyEvent]) every few minutes; Android counts that as user activity, like a press on the remote.
     * An app may send keys to its own window without any permission up to Android 12; where it can't (newer
     * Android, or another window has focus, like a system dialog) this fails quietly.
     *
     * Not while a video cast is paused: someone who paused and walked away may have the TV switch off.
     */
    private val stayAwake = object : Runnable {
        override fun run() {
            main.postDelayed(this, AWAKE_EVERY_MS)
            val casting = when (Cast.mode) {
                Cast.Mode.IDLE -> false
                Cast.Mode.VIDEO -> !Cast.videoPaused()
                else -> true
            }
            if (!casting || !hasWindowFocus()) return
            // the sync call waits until the key is handled, by this main thread: send it from another one
            Thread({
                try {
                    Instrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_UNKNOWN)
                } catch (e: Exception) {
                    Log.i(TAG, "stay awake: ${e.message}")
                }
            }, "RavCast-awake").start()
        }
    }

    // ---- remote ----

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN) return true // [stayAwake]'s key
        val down = event.action == KeyEvent.ACTION_DOWN
        if (settings.isOpen) return settings.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_PROG_YELLOW -> { if (down && event.repeatCount == 0) updateNow(); return true }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> {
                if (down && event.repeatCount == 0 && home.visibility == View.VISIBLE) settings.open()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> if (Cast.mode == Cast.Mode.VIDEO) {
                if (down && event.repeatCount == 0) {
                    Cast.togglePause()
                    showBlip(if (Cast.videoPaused()) "❚❚  Pauze" else "▶  Speelt")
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

    // ---- SettingsPanel.Host ----

    /**
     * "Weergeven vóór andere apps": lets [CastService] open RavCast when a new cast starts while another app is
     * on screen. Some TV builds have no screen for it; then the app's own settings page, else a hint.
     */
    override fun openOverlaySettings() {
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

    override fun updateText(): Pair<String, Boolean> {
        val r = Updater.shared(this).available
        return if (r != null) "Versie ${r.name} staat klaar  ·  OK installeert" to true
        else "Versie ${versionName()}  ·  OK zoekt een update" to false
    }

    override fun onPanelClosed() {
        settingsBtn.requestFocus()
        refreshStatus()
    }

    override fun updateNow() {
        val u = Updater.shared(this)
        if (u.busy) return showBlip("Update wordt gedownload…")
        u.available?.let { u.install(it); return }
        showBlip("Zoeken naar een update…")
        u.check(force = true) { r ->
            showUpdate(r != null)
            if (r != null) u.install(r) else showBlip("RavCast is up-to-date")
        }
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }

    private fun showUpdate(available: Boolean) {
        updateBtn.visibility = if (available) View.VISIBLE else View.GONE
        settings.refresh()
    }

    private val hideBlip = Runnable { blip.animate().alpha(0f).setDuration(200).withEndAction { blip.visibility = View.GONE }.start() }

    private fun showBlip(msg: String) {
        blip.text = msg
        blip.animate().cancel()
        blip.alpha = 1f
        blip.visibility = View.VISIBLE
        main.removeCallbacks(hideBlip)
        main.postDelayed(hideBlip, 1600)
    }

    // ---- home screen ----

    private fun buildHome(): FrameLayout = FrameLayout(this).apply {
        bokeh = BokehView(context)
        addView(bokeh, FrameLayout.LayoutParams(-1, -1))

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(PAD), 0, dp(PAD), dp(56))
        }
        addView(content, FrameLayout.LayoutParams(-1, -1))

        // header: like RavLauncher's, title left, clock and round buttons right
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(Rav.font(TextView(context)).apply {
            textSize = 30f
            text = "RavCast"
            setTextColor(Color.WHITE)
            letterSpacing = 0.01f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        clock = Rav.font(TextView(context)).apply { textSize = 19f; setTextColor(Rav.SOFT) }
        header.addView(clock, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(14) })
        updateBtn = roundButton(R.drawable.ic_update, Rav.AMBER) { updateNow() }.apply { visibility = View.GONE }
        settingsBtn = roundButton(R.drawable.ic_settings) { settings.open() }
        header.addView(updateBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
        header.addView(settingsBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
        content.addView(header, LinearLayout.LayoutParams(-1, dp(HEADER_H)))

        // the message, low on the left, with lots of air above it
        content.addView(View(context), LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(Rav.caps(TextView(context)).apply { text = "AirPlay" },
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(10) })
        headline = Rav.font(TextView(context), 250).apply {
            textSize = 40f
            setTextColor(Color.WHITE)
            letterSpacing = -0.01f
        }
        content.addView(headline)
        subline = Rav.font(TextView(context)).apply {
            textSize = 14f
            setTextColor(Rav.SOFT)
            setLineSpacing(0f, 1.3f)
        }
        content.addView(subline, LinearLayout.LayoutParams(dp(620), -2).apply { topMargin = dp(14) })

        // status pill: receiver state and address
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(Rav.ROW_FILL); cornerRadius = dp(18).toFloat(); setStroke(maxOf(1, dp(0.75f)), Rav.ROW_EDGE)
            }
            foreground = Rav.glassEdge(context, 18)
        }
        statusDot = View(context)
        pill.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(10) })
        status = Rav.font(TextView(context)).apply { textSize = 11f; setTextColor(Rav.SOFT) }
        pill.addView(status)
        content.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(36) })
    }

    private fun refreshStatus() {
        if (!::headline.isInitialized) return
        main.removeCallbacks(statusRetry)
        val name = CastService.name(this)
        if (Cast.mode == Cast.Mode.AUDIO) {
            headline.text = "Muziek via AirPlay"
            subline.text = "Het geluid komt uit de TV. Volume en nummers bedien je op je iPhone, iPad of Mac."
        } else {
            headline.text = "Klaar om te casten"
            subline.text = "Kies “$name” bij Scherm synchroniseren of AirPlay op je iPhone, iPad of Mac. " +
                "Ga je tussendoor naar een andere app, dan loopt de cast door: open RavCast en hij is er weer."
        }
        val ready = CastService.ready
        statusDot.background = Rav.oval(if (ready) Rav.AMBER else Rav.FAINT)
        status.text = (if (ready) "Ontvanger actief" else "Ontvanger start…") + (localIp()?.let { "  ·  $it" } ?: "")
        if (!ready) main.postDelayed(statusRetry, 1000)
    }

    private val statusRetry = Runnable { refreshStatus() }

    private val tick = object : Runnable {
        override fun run() {
            clock.text = DateFormat.format("HH:mm", Date())
            main.postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000)
        }
    }

    /** RavLauncher's round header button: glassy circle, white with dark ink when focused. */
    private fun roundButton(icon: Int, tint: Int = Color.WHITE, onClick: () -> Unit) = ImageView(this).apply {
        setImageResource(icon)
        setColorFilter(tint)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        alpha = 0.75f
        isFocusable = true
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x22FFFFFF) }
        setOnClickListener { onClick() }
        setOnFocusChangeListener { v, has ->
            (v.background as GradientDrawable).setColor(if (has) Color.WHITE else 0x22FFFFFF)
            (v as ImageView).setColorFilter(if (has) Rav.INK else tint)
            v.alpha = if (has) 1f else 0.75f
        }
    }

    private fun dp(v: Number) = Rav.dp(this, v)

    private fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (e: Exception) { null }

    companion object {
        private const val TAG = "RavCast"
        /** Well within the shortest switch-off time the TV offers. */
        private const val AWAKE_EVERY_MS = 4 * 60_000L
        private const val PAD = 56
        private const val HEADER_H = 132
    }
}
