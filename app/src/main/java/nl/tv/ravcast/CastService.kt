package nl.tv.ravcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.github.serezhka.airplay.server.AirPlayConfig
import com.github.serezhka.airplay.server.AirPlayServer
import com.github.serezhka.airplay.server.discovery.TxtRecords
import kotlin.random.Random

/**
 * Keeps the AirPlay receiver running in the background (foreground service), so RavCast is always in the
 * sender's AirPlay list and a cast survives switching to another app. Started by [MainActivity] and at boot.
 */
class CastService : Service() {
    @Volatile private var server: AirPlayServer? = null
    private val registrations = mutableListOf<NsdManager.RegistrationListener>()
    private var multicast: WifiManager.MulticastLock? = null
    private var config: AirPlayConfig? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Cast.init(this)
        startForeground(1, notification())
        Cast.onStreamStarted = ::bringToFront
        instance = this
        Thread({ startServer() }, "RavCast-start").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        if (instance === this) instance = null
        unadvertise()
        server?.stop()
        multicast?.release()
        Cast.onStreamStarted = null
        super.onDestroy()
    }

    private fun startServer() {
        try {
            multicast = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                .createMulticastLock("RavCast").apply { setReferenceCounted(false); acquire() }
            val config = AirPlayConfig().apply {
                serverName = name(this@CastService)
                width = 1920
                height = 1080
                fps = 60
                isHlsEnabled = true
            }
            this.config = config
            val s = AirPlayServer(config, Cast)
            s.start()
            server = s
            advertise()
            Log.i(TAG, "AirPlay receiver on port ${s.port}")
        } catch (e: Exception) {
            Log.e(TAG, "start", e)
        }
    }

    private fun unadvertise() {
        val nsd = getSystemService(NsdManager::class.java)
        registrations.forEach { try { nsd.unregisterService(it) } catch (_: Exception) {} }
        registrations.clear()
    }

    /** New name: senders see it right away (a running cast keeps going). */
    private fun renamed(name: String) {
        config?.serverName = name
        if (server == null) return
        unadvertise()
        advertise()
    }

    @Synchronized
    private fun advertise() {
        val s = server ?: return
        val port = s.port
        val pk = s.publicKeyHex()
        val name = config?.serverName ?: DEFAULT_NAME
        val nsd = getSystemService(NsdManager::class.java)
        val id = deviceId()
        fun register(name: String, type: String, txt: Map<String, String>) {
            val info = NsdServiceInfo().apply {
                serviceName = name
                serviceType = type
                setPort(port)
                txt.forEach { (k, v) -> setAttribute(k, v) }
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) { Log.i(TAG, "registered ${info.serviceName} $type") }
                override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) { Log.w(TAG, "register $type failed $error") }
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
            }
            registrations += listener
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }
        register(name, "_airplay._tcp", TxtRecords.airPlay(id, true, pk))
        register(id.replace(":", "") + "@" + name, "_raop._tcp", TxtRecords.raop(true, pk))
    }

    /** A made-up but stable MAC-style id (Android doesn't hand out the real one); senders remember receivers by it. */
    private fun deviceId(): String {
        val prefs = getSharedPreferences("ravcast", MODE_PRIVATE)
        prefs.getString("deviceId", null)?.let { return it }
        val b = Random.nextBytes(6).also { it[0] = ((it[0].toInt() and 0xFC) or 0x02).toByte() } // locally administered
        val id = b.joinToString(":") { "%02X".format(it) }
        prefs.edit().putString("deviceId", id).apply()
        return id
    }

    /**
     * A new cast started while RavCast isn't on screen: wake the TV if it is in standby (and "TV aanzetten" is on),
     * then open RavCast (allowed when "Weergeven vóór andere apps" is on; RavCast itself also turns the screen on).
     */
    private fun bringToFront() {
        if (wakeEnabled(this)) wakeScreen()
        try {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.i(TAG, "can't open RavCast from the background: ${e.message}")
        }
    }

    /**
     * Switches the screen on from standby, like the power key: a short wake lock that wakes the device. Works while
     * the TV is in standby with the network still on (Philips: "Snel inschakelen" / "Inschakelen met Wi-Fi"),
     * which is what lets the sender reach RavCast at all.
     */
    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isInteractive) return
        Log.i(TAG, "cast while in standby: waking the TV")
        try {
            pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "RavCast:wake",
            ).acquire(10_000)
        } catch (e: Exception) {
            Log.w(TAG, "can't wake the TV: ${e.message}")
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cast", "RavCast", NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "cast")
            .setSmallIcon(R.drawable.ic_ravcast)
            .setContentTitle("RavCast")
            .setContentText("Klaar voor AirPlay")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    /** Starts the receiver after a reboot, so the TV shows up in AirPlay without opening RavCast first. */
    class Boot : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BOOT_COMPLETED) start(ctx)
        }
    }

    companion object {
        private const val TAG = "RavCast"
        const val DEFAULT_NAME = "RavCast"
        @Volatile private var instance: CastService? = null

        /** The name senders show in their AirPlay list. */
        fun name(ctx: Context): String =
            ctx.getSharedPreferences("ravcast", MODE_PRIVATE).getString("name", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_NAME

        fun setName(ctx: Context, name: String) {
            val clean = name.trim().take(40).ifEmpty { DEFAULT_NAME }
            ctx.getSharedPreferences("ravcast", MODE_PRIVATE).edit().putString("name", clean).apply()
            instance?.let { svc -> Thread({ svc.renamed(clean) }, "RavCast-rename").start() }
        }

        /** "TV aanzetten": wake the TV from standby when a cast comes in. On unless turned off in the settings. */
        fun wakeEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences("ravcast", MODE_PRIVATE).getBoolean("wake", true)

        fun setWakeEnabled(ctx: Context, on: Boolean) {
            ctx.getSharedPreferences("ravcast", MODE_PRIVATE).edit().putBoolean("wake", on).apply()
        }

        /** True once the receiver is up and announced. */
        val ready: Boolean get() = instance?.server != null

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, CastService::class.java))
        }
    }
}
