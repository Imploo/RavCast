package nl.tv.ravcast

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Self-update from GitHub releases. Every release carries ravcast.json:
 *   {"versionCode": 12, "versionName": "2026.11.3", "url": "https://github.com/.../RavCast-2026.11.3.apk"}
 * The newest one is always at releases/latest/download/ravcast.json of the public repo RavCast-releases
 * (the source repo is private, and the app downloads without logging in).
 * One per process ([shared]), so the throttle survives switching activities. The viewer shows a yellow update button
 * while [available] is set; the button (phone) or the remote's yellow key installs it.
 */
class Updater private constructor(private val ctx: Context) {
    data class Release(val code: Long, val name: String, val url: String)

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var lastCheck = 0L
    @Volatile var busy = false
        private set

    /** The release waiting to be installed, or null when this build is the newest. */
    var available: Release? = null
        private set

    private val installedCode: Long
        get() = ctx.packageManager.getPackageInfo(ctx.packageName, 0).let {
            if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong()
        }

    /** Checks at most once per [CHECK_EVERY_MS] (unless [force]); calls [onResult] on the main thread. */
    fun check(force: Boolean = false, onResult: (Release?) -> Unit) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCheck < CHECK_EVERY_MS) return
        lastCheck = now
        io.execute {
            val found = try {
                val json = JSONObject(get(MANIFEST_URL).decodeToString())
                Release(json.getLong("versionCode"), json.getString("versionName"), json.getString("url"))
                    .takeIf { it.code > installedCode }
            } catch (e: Exception) {
                Log.w(TAG, "update check", e)
                available // keep what we knew when offline
            }
            main.post { available = found; onResult(found) }
        }
    }

    /** Downloads [r] and hands it to the package installer (asks to confirm; afterwards RavCast is closed and starts fresh from the launcher). */
    fun install(r: Release) {
        if (busy) return
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            toast("Sta eerst toe dat RavCast apps installeert en probeer het dan opnieuw")
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        busy = true
        toast("Update ${r.name} downloaden…")
        io.execute {
            try {
                val dir = File(ctx.cacheDir, "update").apply { deleteRecursively(); mkdirs() }
                val apk = File(dir, "update.apk")
                download(r.url, apk)
                val installer = ctx.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    .apply { setAppPackageName(ctx.packageName) }
                val id = installer.createSession(params)
                installer.openSession(id).use { s ->
                    s.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        s.fsync(out)
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val pi = PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallResult::class.java), flags)
                    s.commit(pi.intentSender)
                }
                apk.delete()
            } catch (e: Exception) {
                Log.w(TAG, "update install", e)
                main.post { toast("Update mislukt: ${e.message}") }
            } finally {
                busy = false
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        instanceFollowRedirects = true // github.com -> objects.githubusercontent.com, both https
        setRequestProperty("User-Agent", "RavCast")
        if (responseCode !in 200..299) throw IllegalStateException("HTTP $responseCode for $url")
    }

    private fun get(url: String): ByteArray = open(url).run { try { inputStream.use { it.readBytes() } } finally { disconnect() } }

    private fun download(url: String, to: File) = open(url).run {
        try { inputStream.use { input -> to.outputStream().use { input.copyTo(it) } } } finally { disconnect() }
    }

    /** Result of the install session: asks the user to confirm, or reports a failure. */
    class InstallResult : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "update installed")
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    Log.w(TAG, "update failed: $status $msg")
                    if (status != PackageInstaller.STATUS_FAILURE_ABORTED)
                        Toast.makeText(ctx, "Update mislukt: ${msg ?: status}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        private const val TAG = "RavCastUpdate"
        const val MANIFEST_URL = "https://github.com/Imploo/RavCast-releases/releases/latest/download/ravcast.json"
        private const val CHECK_EVERY_MS = 30 * 60 * 1000L

        @Volatile private var instance: Updater? = null
        fun shared(ctx: Context): Updater =
            instance ?: synchronized(this) { instance ?: Updater(ctx.applicationContext).also { instance = it } }
    }
}
