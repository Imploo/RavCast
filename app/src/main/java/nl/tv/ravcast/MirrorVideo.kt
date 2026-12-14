package nl.tv.ravcast

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import com.github.serezhka.airplay.protocol.mirror.H264SpsDimensions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Screen-mirroring video: Annex-B H.264 access units from the sender, decoded by the TV's hardware decoder.
 *
 * The decoder lives as long as the stream, not as long as the screen. Without a screen (RavCast in the
 * background, or the stream started before RavCast was opened) it decodes into a parked surface and drops
 * every picture, so its reference frames stay intact; [attach] points it at the real screen again and the
 * next picture shows there. No reconnect needed.
 */
class MirrorVideo(private val onSize: (Int, Int) -> Unit, private val onFirstFrame: () -> Unit) {
    private val queue = LinkedBlockingQueue<ByteArray>(600)
    @Volatile private var running = true
    @Volatile private var screen: Surface? = null
    @Volatile private var screenChanged = false
    private val parked: Surface by lazy { Surface(SurfaceTexture(false)) }
    private val thread = Thread(::loop, "RavCast-video").apply { start() }

    /** One access unit (SPS+PPS, or a frame), Annex-B. Called on a network thread. */
    fun feed(au: ByteArray) {
        if (!queue.offer(au)) {
            // decoder can't keep up (or is stuck): drop the backlog, keep the codec config
            queue.clear()
            queue.offer(au)
        }
    }

    @Volatile private var applied: java.util.concurrent.CountDownLatch? = null

    /**
     * The screen to show pictures on, or null to park (keep decoding, show nothing). Waits (briefly) until the
     * decoder has switched, so a screen that is going away is no longer drawn on when this returns.
     */
    fun attach(surface: Surface?) {
        val latch = java.util.concurrent.CountDownLatch(1)
        applied = latch
        screen = surface
        screenChanged = true
        if (thread.isAlive) latch.await(500, TimeUnit.MILLISECONDS)
    }

    fun release() {
        running = false
        thread.interrupt()
    }

    private var codec: MediaCodec? = null
    private var sps: ByteArray? = null
    private var target: Surface? = null
    private var firstShown = false

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                if (screenChanged) retarget()
                val au = queue.poll(5, TimeUnit.MILLISECONDS)
                if (au != null) handle(au)
                drain(info)
            }
        } catch (e: InterruptedException) {
            // released
        } catch (e: Exception) {
            Log.w(TAG, "video loop", e)
        } finally {
            close()
            try { parked.release() } catch (_: Exception) {}
        }
    }

    /** Last codec config (SPS, PPS), to reopen the decoder after an error without waiting for a new one. */
    private var config: Pair<ByteArray, ByteArray?>? = null

    private fun handle(au: ByteArray) {
        val isConfig = au.size > 4 && (au[4].toInt() and 0x1F) == 7
        if (isConfig) {
            val nals = nals(au)
            val spsNal = nals.first()
            val ppsNal = nals.firstOrNull { type(au, it) == 8 }
            val newSps = au.copyOfRange(spsNal.first, spsNal.last)
            if (codec == null || !newSps.contentEquals(sps)) {
                // new stream or new resolution (rotation, other window size): start a fresh decoder
                close()
                sps = newSps
                config = au.copyOfRange(spsNal.first - 4, spsNal.last) to ppsNal?.let { au.copyOfRange(it.first - 4, it.last) }
                config?.let { open(it.first, it.second) }
                return
            }
            if (nals.all { type(au, it) == 7 || type(au, it) == 8 }) return // repeated config, nothing new
        }
        if (codec == null) config?.let { (s, p) -> sps = s.copyOfRange(4, s.size); open(s, p) }
        val c = codec ?: return // no config yet: frames can't be decoded
        try {
            val idx = c.dequeueInputBuffer(20_000)
            if (idx < 0) return // decoder full: drop this frame (it recovers at the next one that fits)
            val buf = c.getInputBuffer(idx) ?: return
            buf.clear()
            if (au.size > buf.capacity()) { c.queueInputBuffer(idx, 0, 0, 0, 0); return }
            buf.put(au)
            c.queueInputBuffer(idx, 0, au.size, System.nanoTime() / 1000, 0)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "queue", e)
            close()
        }
    }

    private fun open(spsAnnexB: ByteArray, ppsAnnexB: ByteArray?) {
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
        target = screen ?: parked
        screenChanged = false
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(format, target, null, 0)
            c.start()
        } catch (e: Exception) {
            Log.w(TAG, "open decoder", e)
            c.release()
            return
        }
        codec = c
        firstShown = false
        Log.i(TAG, "decoder ${c.name} ${w}x$h")
        onSize(w, h)
    }

    private fun retarget() {
        screenChanged = false
        try { retargetNow() } finally { applied?.countDown() }
    }

    private fun retargetNow() {
        val c = codec ?: return
        val want = screen ?: parked
        if (want === target) return
        try {
            c.setOutputSurface(want)
            target = want
            firstShown = false
        } catch (e: Exception) {
            // decoder can't switch: start over at the next codec config / keyframe
            Log.w(TAG, "setOutputSurface", e)
            close()
        }
    }

    private fun drain(info: MediaCodec.BufferInfo) {
        val c = codec ?: return
        try {
            while (true) {
                val idx = c.dequeueOutputBuffer(info, 0)
                when {
                    idx >= 0 -> {
                        val show = target !== parked
                        c.releaseOutputBuffer(idx, show)
                        if (show && !firstShown) { firstShown = true; onFirstFrame() }
                    }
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
            Log.w(TAG, "drain", e)
            close()
        }
    }

    private fun close() {
        codec?.let { c -> try { c.stop() } catch (_: Exception) {}; try { c.release() } catch (_: Exception) {} }
        codec = null
        sps = null // the next codec config opens a new decoder
    }

    /** NAL unit payload ranges (start after the 00 00 00 01 start code, end exclusive). */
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

    // IntRange.last is used as exclusive end here
    private fun type(au: ByteArray, r: IntRange) = if (r.first < au.size) au[r.first].toInt() and 0x1F else -1

    companion object { private const val TAG = "RavCastVideo" }
}
