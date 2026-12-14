package nl.tv.ravcast

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.github.serezhka.airplay.protocol.mirror.H264SpsDimensions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Screen-mirroring video: Annex-B H.264 access units from the sender, decoded by the TV's hardware decoder
 * into a [GlScreen], which puts them on RavCast's screen while it's visible.
 *
 * The stream outlives the screen: in the background decoding just goes on (the decoder's output never moves),
 * and coming back shows the newest picture at once.
 *
 * Senders only send a key frame at the start and when the resolution changes, so a decoder that has to start
 * over (the TV took it for another app, or it failed) can't show anything from the live stream alone. Therefore
 * everything since the last key frame is kept ([gop], up to [GOP_MAX_BYTES]); a new decoder first gets the codec
 * config and that history, then the live stream continues where it was.
 */
class MirrorVideo(private val onSize: (Int, Int) -> Unit, onShown: () -> Unit) {
    private val queue = LinkedBlockingQueue<ByteArray>(600)
    @Volatile private var running = true
    private val screen = GlScreen(onShown)
    private val thread = Thread(::loop, "RavCast-video").apply { start() }

    /** One access unit (SPS+PPS, or a frame), Annex-B. Called on a network thread. */
    fun feed(au: ByteArray) {
        if (!running) return
        if (!queue.offer(au)) {
            Log.w(TAG, "video backlog full, waiting")
            queue.offer(au, 2, TimeUnit.SECONDS) // never drop on purpose: a lost frame breaks pictures until the next key frame
        }
    }

    /** RavCast's screen, or null when it's going away. */
    fun attach(surface: Surface?) = screen.setWindow(surface)

    fun redraw() = screen.redraw()

    fun release() {
        running = false
        thread.interrupt()
    }

    private var codec: MediaCodec? = null
    private var sps: ByteArray? = null
    private var config: Pair<ByteArray, ByteArray?>? = null
    private val gop = ArrayList<ByteArray>()
    private var gopBytes = 0L
    private var gopComplete = false
    private var nextOpenTry = 0L

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val au = queue.poll(5, TimeUnit.MILLISECONDS)
                if (au != null) handle(au)
                else if (codec == null) ensureCodec() // keep trying while the TV gives the decoder back
                drain(info)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.w(TAG, "video loop", e)
        } finally {
            close()
            screen.release()
        }
    }

    private fun handle(au: ByteArray) {
        if (au.size > 4 && nalType(au, 4) == 7) {
            val nals = nals(au)
            val spsNal = nals.first()
            val newSps = au.copyOfRange(spsNal.first, spsNal.last)
            if (newSps.contentEquals(sps)) return // repeated config
            // new stream or new resolution (rotation, other window size): a fresh decoder and history
            close()
            sps = newSps
            val ppsNal = nals.firstOrNull { nalType(au, it.first) == 8 }
            config = au.copyOfRange(spsNal.first - 4, spsNal.last) to ppsNal?.let { au.copyOfRange(it.first - 4, it.last) }
            gop.clear(); gopBytes = 0; gopComplete = false
            nextOpenTry = 0
            ensureCodec()
            return
        }
        remember(au)
        if (codec == null) { ensureCodec(); return } // a reopen feeds this frame from the history
        if (!queueFrame(au)) close()
    }

    /** Keeps the frame in the history since the last key frame. */
    private fun remember(au: ByteArray) {
        if (isKeyFrame(au)) {
            gop.clear(); gopBytes = 0; gopComplete = true
        }
        if (!gopComplete) return
        gop += au
        gopBytes += au.size
        if (gopBytes > GOP_MAX_BYTES) {
            // too long since the last key frame to keep: a decoder that starts over waits for the next one
            Log.i(TAG, "history over ${GOP_MAX_BYTES / 1_000_000} MB, dropped")
            gop.clear(); gopBytes = 0; gopComplete = false
        }
    }

    /** Opens a decoder (at most once a second while it keeps failing) and replays the history into it. */
    private fun ensureCodec() {
        val (s, p) = config ?: return
        val now = SystemClock.elapsedRealtime()
        if (now < nextOpenTry) return
        nextOpenTry = now + 1000
        if (!open(s, p)) return
        if (gop.isNotEmpty()) Log.i(TAG, "replaying ${gop.size} frames (${gopBytes / 1000} kB) since the key frame")
        val info = MediaCodec.BufferInfo()
        for (f in gop) {
            if (!queueFrame(f, waitUs = 100_000)) { close(); return }
            drain(info)
        }
    }

    private fun queueFrame(au: ByteArray, waitUs: Long = 20_000): Boolean {
        val c = codec ?: return false
        return try {
            var idx = c.dequeueInputBuffer(waitUs)
            if (idx < 0) {
                // decoder full: let it put pictures out, then wait once more (never skip a frame)
                drain(MediaCodec.BufferInfo())
                if (codec !== c) return false
                idx = c.dequeueInputBuffer(200_000)
                if (idx < 0) { Log.w(TAG, "decoder stuck"); return false }
            }
            val buf = c.getInputBuffer(idx) ?: return false
            buf.clear()
            if (au.size > buf.capacity()) { Log.w(TAG, "frame too big ${au.size}"); c.queueInputBuffer(idx, 0, 0, 0, 0); return true }
            buf.put(au)
            c.queueInputBuffer(idx, 0, au.size, SystemClock.elapsedRealtimeNanos() / 1000, 0)
            true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "decoder lost (${e.message}), starting over")
            false
        }
    }

    private fun open(spsAnnexB: ByteArray, ppsAnnexB: ByteArray?): Boolean {
        val dims = H264SpsDimensions.parse(spsAnnexB.copyOfRange(4, spsAnnexB.size)).orElse(null)
        val w = dims?.width() ?: 1920
        val h = dims?.height() ?: 1080
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(spsAnnexB))
            if (ppsAnnexB != null) setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(ppsAnnexB))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
            if (android.os.Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = try { MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC) } catch (e: Exception) {
            Log.w(TAG, "no decoder", e); return false
        }
        try {
            c.configure(format, screen.input, null, 0)
            c.start()
        } catch (e: Exception) {
            Log.w(TAG, "open decoder (busy?)", e)
            c.release()
            return false
        }
        codec = c
        Log.i(TAG, "decoder ${c.name} ${w}x$h")
        onSize(w, h)
        return true
    }

    private fun drain(info: MediaCodec.BufferInfo) {
        val c = codec ?: return
        try {
            while (true) {
                val idx = c.dequeueOutputBuffer(info, 0)
                when {
                    idx >= 0 -> c.releaseOutputBuffer(idx, true)
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = c.outputFormat
                        var w = f.getInteger(MediaFormat.KEY_WIDTH)
                        var h = f.getInteger(MediaFormat.KEY_HEIGHT)
                        if (f.containsKey("crop-right") && f.containsKey("crop-left")) {
                            w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
                            h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
                        }
                        onSize(w, h)
                    }
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                    else -> {}
                }
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "decoder lost (${e.message}), starting over")
            close()
        }
    }

    private fun close() {
        codec?.let { c -> try { c.stop() } catch (_: Exception) {}; try { c.release() } catch (_: Exception) {} }
        codec = null
    }

    /** True when the access unit holds an IDR slice (after any SEI / AUD in front of it). */
    private fun isKeyFrame(au: ByteArray): Boolean {
        var i = 0
        while (i + 4 < au.size) {
            if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 0 && au[i + 3].toInt() == 1) {
                when (nalType(au, i + 4)) {
                    5 -> return true
                    1 -> return false // first slice is not IDR
                }
                i += 4
            } else i++
        }
        return false
    }

    /** NAL unit payload ranges (start after the 00 00 00 01 start code; `last` is the exclusive end). */
    private fun nals(au: ByteArray): List<IntRange> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 < au.size) {
            if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 0 && au[i + 3].toInt() == 1) {
                starts += i + 4; i += 4
            } else i++
        }
        return starts.mapIndexed { n, s -> IntRange(s, if (n + 1 < starts.size) starts[n + 1] - 4 else au.size) }
    }

    private fun nalType(au: ByteArray, at: Int) = if (at < au.size) au[at].toInt() and 0x1F else -1

    companion object {
        private const val TAG = "RavCastVideo"
        private const val GOP_MAX_BYTES = 96L * 1024 * 1024
    }
}
